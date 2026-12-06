package org.llm4s.agent.harness

import org.llm4s.annotation.Experimental
import org.llm4s.error.{ CancelledError, LLMError, ValidationError }
import org.llm4s.llmconnect.config.EmbeddingModelConfig
import org.llm4s.llmconnect.model.{ EmbeddingRequest, EmbeddingResponse, InputPurpose }
import org.llm4s.llmconnect.provider.EmbeddingProvider
import org.llm4s.types.Result

/**
 * How a [[LongTermStore]] indexes its items for [[LongTermStore.semanticSearch]] (#2771; spec
 * `docs/superpowers/specs/2026-12-05-semantic-long-term-store-design.md`): the provider and model that embed them, and
 * which of an item's fields are embedded.
 *
 * An item's text is the strings of its value - every string in it, in document order, with no `fields`; otherwise
 * the strings under those top-level fields of an object value, in the order `fields` names them - joined by a
 * newline. Keys and field names are not embedded. An item with no such string is not indexed, and no semantic
 * search returns it. Nor does one return an item whose text the provider refuses to embed - one longer than the
 * model's input, say: the text is sent whole, the search leaves the item out, logs its key and ranks the rest, and
 * each later search asks once more for it, until the item is rewritten to fit.
 *
 * Every instance over one store's storage is given the same index, as it is given the same limits: a vector is kept
 * with the model (name and dimensions) and the digest of the text it embeds, and one that no longer matches the
 * item's text or the store's model is embedded again.
 *
 * @param provider embeds items, as documents, and queries, as queries ([[org.llm4s.llmconnect.model.InputPurpose]])
 * @param model    the embedding model and its dimensions; every vector it returns must have that many
 * @param fields   the top-level fields of an object value whose strings are embedded; empty for every string
 */
@Experimental
final case class StoreIndex private (provider: EmbeddingProvider, model: EmbeddingModelConfig, fields: Vector[String]):
  def withProvider(provider: EmbeddingProvider): StoreIndex = StoreIndex(provider, model, fields)
  def withModel(model: EmbeddingModelConfig): StoreIndex    = StoreIndex(provider, model, fields)
  def withFields(fields: Vector[String]): StoreIndex        = StoreIndex(provider, model, fields)

  /** The model a stored vector is kept with: its name and dimensions, so a change of either embeds again. */
  private[llm4s] def modelId: String = s"${model.name.asString}/${model.dimensions}"

  /** The text of `value` this index embeds, or `None` when it has none. */
  private[llm4s] def text(value: ujson.Value): Option[String] =
    val strings = if fields.isEmpty then StoreIndex.strings(value).toVector else fieldStrings(value)
    Option.when(strings.exists(_.nonEmpty))(strings.mkString("\n"))

  private def fieldStrings(value: ujson.Value): Vector[String] = value match
    case ujson.Obj(o) => fields.flatMap(f => o.get(f).toVector.flatMap(StoreIndex.strings))
    case _            => Vector.empty

@Experimental
object StoreIndex:

  def apply(
    provider: EmbeddingProvider,
    model: EmbeddingModelConfig,
    fields: Vector[String] = Vector.empty
  ): StoreIndex =
    require(model.dimensions > 0, s"the model's dimensions must be positive, was ${model.dimensions}")
    new StoreIndex(provider, model, fields)

  private val logger = org.slf4j.LoggerFactory.getLogger(classOf[StoreIndex])

  /** How many texts one embedding request carries. */
  private[llm4s] val Batch: Int = 64

  /**
   * Whether a semantic search may run: the namespace and the query within the store's bounds, as a `search`'s are,
   * `limit` at least 1, and a query that is not blank, as a query with no text has no meaning to rank by.
   */
  private[llm4s] def checkQuery(ns: Namespace, query: String, limit: Int): Result[Unit] =
    LongTermStore.checked("search", ns, query).flatMap(_ => Text.checkLimit("search", query, limit)).flatMap { _ =>
      if query.isBlank then Left(BackendRefused("search", Text.quoted(query), "the query is blank")) else Right(())
    }

  private def strings(v: ujson.Value): Iterator[String] = v match
    case ujson.Str(s) => Iterator(s)
    case ujson.Arr(a) => a.iterator.flatMap(strings)
    case ujson.Obj(o) => o.valuesIterator.flatMap(strings)
    case _            => Iterator.empty

  /**
   * The digest a vector is kept with: SHA-256 of the text written as ASCII JSON, so every string - an unpaired
   * surrogate included - has one of its own.
   */
  private[llm4s] def digest(text: String): String =
    val bytes = ujson.write(ujson.Str(text), escapeUnicode = true).getBytes(java.nio.charset.StandardCharsets.US_ASCII)
    java.security.MessageDigest.getInstance("SHA-256").digest(bytes).map(b => f"${b & 0xff}%02x").mkString

  /** A stored item's vector: the digest of the text it embeds, the model that embedded it, and the vector. */
  final private[llm4s] case class Indexed(digest: String, model: String, vector: Array[Float]):
    override def equals(other: Any): Boolean = other match
      case that: Indexed =>
        digest == that.digest && model == that.model && java.util.Arrays.equals(vector, that.vector)
      case _ => false
    override def hashCode: Int = (digest, model, java.util.Arrays.hashCode(vector)).hashCode

  /**
   * What a semantic search found, the vectors it embedded on the way, by key, for the store to keep, and the keys of
   * the items it left out because the provider refused to embed their text.
   */
  final private[llm4s] case class Found(
    listing: Listing[ScoredEntry],
    fresh: Vector[(String, Indexed)],
    skipped: Vector[String] = Vector.empty
  )

  /** An entry to embed: the entry, its text and the text's digest. */
  private type Stale = (StoreEntry, String, String)

  /**
   * The semantic search every store runs (#2771), over `entries`, its namespace as read: each entry's text
   * ([[StoreIndex.text]]); its vector from `kept` when that one embeds the same text with the same model, otherwise
   * embedded now, in batches of [[Batch]]; `query` embedded as a query; and the entries ranked by cosine similarity to
   * it, best first, ties in key order ([[LongTermStore.KeyOrder]]), at most `limit`. A score that is not a number -
   * a provider's vector held one, or overflowed - ranks last. A provider that fails, or answers with the wrong number
   * of vectors or vectors of the wrong length, fails the search, with one exception: an item the provider refuses to
   * embed ([[embedItems]]) is left out of the ranking, and of `fresh`, and named in `skipped`.
   */
  private[llm4s] def search(
    index: StoreIndex,
    query: String,
    entries: Vector[StoreEntry],
    kept: String => Option[Indexed],
    limit: Int
  ): Result[Found] =
    val model = index.modelId
    val texts = entries.flatMap(e => index.text(e.item.value).map(t => (e, t, digest(t))))
    val dims  = index.model.dimensions
    val usable = texts.flatMap { (e, _, d) =>
      kept(e.key).filter(i => i.digest == d && i.model == model && i.vector.length == dims).map(e.key -> _.vector)
    }.toMap
    val stale = texts.filterNot((e, _, _) => usable.contains(e.key))
    for
      queryVector <- embed(index, Vector(query), InputPurpose.Query).map(_.head)
      embedded <- stale
        .grouped(Batch)
        .foldLeft[Result[Vector[(Stale, Array[Float])]]](Right(Vector.empty)) { (done, batch) =>
          done.flatMap(vs => embedItems(index, batch).map(vs ++ _))
        }
    yield
      val fresh   = embedded.map { case ((e, _, d), v) => e.key -> Indexed(d, model, v) }
      val vectors = usable ++ fresh.map((k, i) => k -> i.vector)
      val scored  = texts.flatMap((e, _, _) => vectors.get(e.key).map(v => ScoredEntry(e, cosine(queryVector, v))))
      val ranked = scored.sortWith { (a, b) =>
        val byScore = java.lang.Double.compare(rank(b.score), rank(a.score))
        if byScore != 0 then byScore < 0 else LongTermStore.KeyOrder.lt(a.entry.key, b.entry.key)
      }
      val skipped = stale.map(_._1.key).filterNot(vectors.contains)
      if skipped.nonEmpty then
        logger.warn(
          s"a semantic search left out ${skipped.size} item(s) the provider refused to embed (${index.modelId}): " +
            skipped.take(LoggedKeys).map(Text.quoted).mkString(", ")
        )
      Found(Listing.of(ranked.iterator, limit), fresh, skipped)

  /** How many left-out keys one search's warning names. */
  private val LoggedKeys: Int = 8

  /**
   * The value a score is ordered by, so the order is total: a score that is not a number below every other, and
   * `-0.0` as `0.0`, which `Double.compare` tells apart.
   */
  private def rank(score: Double): Double = if score.isNaN then Double.NegativeInfinity else score + 0.0

  /**
   * Whether `error` is the provider refusing these texts, rather than failing: one not worth sending again
   * ([[org.llm4s.error.LLMError.isRetryable]]) that is no cancellation. A request for one text refused so is that
   * text's own fault - longer than the model's input, most often - as the search's query was embedded just before.
   */
  private def refused(error: LLMError): Boolean = !error.isRetryable && !error.isInstanceOf[CancelledError]

  /**
   * `batch` embedded as documents, each entry with its vector. A batch the provider refuses ([[refused]]) is sent
   * again one text at a time, and a text refused alone is left out, so that one item that cannot be embedded does not
   * fail every search of its namespace. Any other failure, and a wrong answer, fails the search.
   */
  private def embedItems(index: StoreIndex, batch: Vector[Stale]): Result[Vector[(Stale, Array[Float])]] =
    val texts = batch.map(_._2)
    index.provider.embed(EmbeddingRequest(texts, index.model, InputPurpose.Document)) match
      case Left(error) if refused(error) =>
        if batch.sizeIs > 1 then
          batch.foldLeft[Result[Vector[(Stale, Array[Float])]]](Right(Vector.empty)) { (done, one) =>
            done.flatMap(vs => embedItems(index, Vector(one)).map(vs ++ _))
          }
        else
          logger.debug(
            s"the provider refused to embed ${batch.map(s => Text.quoted(s._1.key)).mkString}: ${error.message}"
          )
          Right(Vector.empty)
      case answer => answer.flatMap(shaped(index, texts.size, _)).map(batch.zip(_))

  /** `texts` embedded for `purpose`: one vector per text, each of the model's dimensions. */
  private def embed(index: StoreIndex, texts: Vector[String], purpose: InputPurpose): Result[Vector[Array[Float]]] =
    index.provider.embed(EmbeddingRequest(texts, index.model, purpose)).flatMap(shaped(index, texts.size, _))

  /** A provider's answer for `asked` texts as their vectors, or why it is not one: the wrong number, or length. */
  private def shaped(index: StoreIndex, asked: Int, response: EmbeddingResponse): Result[Vector[Array[Float]]] =
    val dims    = index.model.dimensions
    val vectors = response.embeddings.toVector
    if vectors.size != asked then
      Left(
        ValidationError(
          "embeddings",
          s"the provider returned ${vectors.size} vectors for $asked texts (model ${index.modelId})"
        )
      )
    else
      vectors.find(_.size != dims) match
        case Some(wrong) =>
          Left(
            ValidationError(
              "embeddings",
              s"the provider returned a vector of ${wrong.size} dimensions, not the model's $dims (${index.modelId})"
            )
          )
        case None => Right(vectors.map(_.iterator.map(_.toFloat).toArray))

  /** The cosine similarity of `a` and `b`, of one length; 0 when either is all zeros. */
  private[llm4s] def cosine(a: Array[Float], b: Array[Float]): Double =
    var dot, na, nb = 0.0
    var i           = 0
    while i < a.length do
      dot += a(i).toDouble * b(i)
      na += a(i).toDouble * a(i)
      nb += b(i).toDouble * b(i)
      i += 1
    if na == 0.0 || nb == 0.0 then 0.0 else dot / (math.sqrt(na) * math.sqrt(nb))

/** An entry a [[LongTermStore.semanticSearch]] found, with its score: the cosine similarity of its text to the query. */
@Experimental
final case class ScoredEntry(entry: StoreEntry, score: Double)
