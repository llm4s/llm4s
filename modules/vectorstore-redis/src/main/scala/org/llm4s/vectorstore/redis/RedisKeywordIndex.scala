package org.llm4s.vectorstore.redis

import org.llm4s.error.ConfigurationError
import org.llm4s.types.Result
import org.llm4s.vectorstore.{ KeywordDocument, KeywordIndex, KeywordIndexStats, KeywordSearchResult, MetadataFilter }

/**
 * A [[org.llm4s.vectorstore.KeywordIndex]] over a full-text search index of its own on a Redis server with the Redis
 * Query Engine (Redis Stack, or Redis 8 and later): the keyword leg of a hybrid search on the Redis that holds the
 * vectors, so hybrid RAG over [[RedisVectorStore]] needs no second database, and its keyword index outlives the process
 * (#4419, #4598).
 *
 * Give it an index of its own, never the vector store's: `RedisKeywordIndex(config.withIndex("docs-keywords"))`. An
 * index that is not a keyword index (one holding vectors) is refused with a [[org.llm4s.error.ConfigurationError]] by
 * every write and delete, `clear()` included, so the vector store's index and records are never touched through it.
 *
 * Each document is a hash at `llm4s-keyword-index:<keyPrefix><id>` (see [[RedisConfig#effectivePrefix]]): the fixed
 * namespace in front keeps its keys apart from a [[RedisVectorStore]]'s, even when the two share a `keyPrefix` or one
 * index's prefix covers the other's, so writing a chunk's keywords never replaces its vector. It holds its `id`, its `content`
 * and `metadata` as written (neither indexed), and what is searched: `terms`, the content's words (`TEXT`, English
 * stemming, no stopwords), `grams`, the bigrams of its Han, Hiragana, Katakana and Hangul runs (see
 * `RedisKeywordText`), and the metadata tags [[RedisVectorStore]] writes, so a filter selects the same chunks in both
 * legs. The index is created on the first write if it does not exist; reads of an index that does not exist yet answer
 * as an empty index.
 *
 * `search` ranks by BM25 (`SCORER BM25STD` where the server has it, Redis 7.4 and later, else `BM25`), highest first.
 * The query is read as words, never as query syntax, so quotes, `AND`, `*` and `:` are searched for, and a document
 * needs only one of the words. `searchWithHighlights` marks the matched words with `<b>` in one fragment of about
 * `snippetLength` characters (counted as words of six characters) of the indexed words, without the content's
 * punctuation. `topK` is at most the server's `search-max-search-results` (10,000 by default).
 *
 * Re-indexing an id replaces its document. `deleteByPrefix` and `clear()` walk the index's keys with `SCAN`;
 * `clear()` also drops the index, which the next write creates again. Errors are those of [[RedisVectorStore]].
 * `valkey-search` has no full-text search, so this index needs Redis.
 */
final class RedisKeywordIndex private (
  val config: RedisConfig,
  connection: RedisConnection,
  ownsConnection: Boolean
) extends KeywordIndex {

  import RedisKeywordIndex.*
  import RedisQueries.{ entryTag, keyTag, metadataFrom, metadataJson, text, translate, globLiteral, Separator }
  import RedisVectorStore.{ command, fieldMap, isIndexMissing, searchTotal }

  private val prefix   = keyPrefix(config)
  private val commands = new RedisCommands(connection, "redis-keyword-index")
  import commands.{ parse, refused, run }

  private def key(id: String): String = prefix + id

  // ============================================================
  // Writes
  // ============================================================

  override def index(doc: KeywordDocument): Result[Unit] = indexBatch(Seq(doc))

  override def indexBatch(docs: Seq[KeywordDocument]): Result[Unit] =
    if (docs.isEmpty) Right(())
    else
      ensureIndex().flatMap { _ =>
        docs.grouped(WriteBatch).foldLeft[Result[Unit]](Right(())) { (done, batch) =>
          done.flatMap(_ => commands.pipeline("index", batch.flatMap(write)).map(_ => ()))
        }
      }

  /** `DEL` first, so no field of the old document (its grams) survives into the new one. */
  /**
   * One command that sets every field, so it replaces the whole document at once (#4437): a `DEL` before it would let
   * a reader see no document, and a refused `HSET` lose the old one. `grams` and the tags are empty strings when there
   * are none.
   */
  private def write(doc: KeywordDocument): Seq[Seq[Array[Byte]]] = {
    val fields = Seq(
      IdField,
      doc.id,
      ContentField,
      doc.content,
      MetadataField,
      metadataJson(doc.metadata),
      TermsField,
      RedisKeywordText.termsField(doc.content),
      GramsField,
      RedisKeywordText.gramsField(doc.content),
      RedisQueries.TagsField,
      doc.metadata.toSeq.sorted.map { case (k, v) => entryTag(k, v) }.mkString(Separator),
      RedisQueries.KeysField,
      doc.metadata.keys.toSeq.sorted.map(keyTag).mkString(Separator)
    )
    Seq(command("HSET", (key(doc.id) +: fields)*))
  }

  override def delete(id: String): Result[Unit] = deleteBatch(Seq(id))

  override def deleteBatch(ids: Seq[String]): Result[Unit] =
    if (ids.isEmpty) Right(())
    else checkIndex().flatMap(_ => run("delete", command("DEL", ids.map(key)*)).map(_ => ()))

  override def deleteByPrefix(idPrefix: String): Result[Long] =
    checkIndex().flatMap(_ => commands.scanAndDelete(s"${globLiteral(prefix + idPrefix)}*"))

  override def clear(): Result[Unit] =
    for {
      _       <- checkIndex()
      dropped <- connection.execute(command("FT.DROPINDEX", config.index))
      _ <- dropped match {
        case RedisReply.Error(message) if !isIndexMissing(message) => Left(refused("clear", message))
        case _                                                     => Right(())
      }
      _ <- commands.scanAndDelete(s"${globLiteral(prefix)}*")
    } yield ()

  // ============================================================
  // Reads
  // ============================================================

  override def search(
    query: String,
    topK: Int,
    filter: Option[MetadataFilter]
  ): Result[Seq[KeywordSearchResult]] =
    searchMatching(query, topK, filter, highlight = None)

  override def searchWithHighlights(
    query: String,
    topK: Int,
    snippetLength: Int,
    filter: Option[MetadataFilter]
  ): Result[Seq[KeywordSearchResult]] =
    searchMatching(query, topK, filter, highlight = Some(math.max(MinSnippetWords, snippetLength / CharsPerWord)))

  private def searchMatching(
    query: String,
    topK: Int,
    filter: Option[MetadataFilter],
    highlight: Option[Int]
  ): Result[Seq[KeywordSearchResult]] =
    MetadataFilter.refuseComparisons("Redis", filter).toLeft(()).flatMap { _ =>
      (RedisKeywordText.query(query, TermsField, GramsField), text(translate(filter))) match {
        case (Some(words), Some(selected)) if topK > 0 =>
          val full     = if (selected == "*") words else s"($words) ($selected)"
          val returned = Seq(IdField, ContentField, MetadataField) ++ highlight.map(_ => TermsField)
          val highlightArgs = highlight.toSeq.flatMap { length =>
            Seq("HIGHLIGHT", "FIELDS", "1", TermsField, "TAGS", "<b>", "</b>") ++
              Seq("SUMMARIZE", "FIELDS", "1", TermsField, "FRAGS", "1", "LEN", length.toString, "SEPARATOR", " ... ")
          }
          def args(scorer: String) =
            Seq(config.index, full, "WITHSCORES", "SCORER", scorer, "RETURN", returned.size.toString) ++ returned ++
              highlightArgs ++ Seq("LIMIT", "0", topK.toString, "DIALECT", "2")
          scored(args(Bm25Std))
            .flatMap {
              // a server older than Redis 7.4 has no BM25STD: its BM25 ranks by the same formula, unnormalised
              case Left(message) if message.toLowerCase(java.util.Locale.ROOT).contains("scorer") =>
                scored(args(Bm25)).flatMap(_.left.map(refused("search", _)))
              case other => other.left.map(refused("search", _))
            }
            .map(_.map(result(_, highlight.isDefined)))
        case _ => Right(Seq.empty)
      }
    }

  /** The documents an `FT.SEARCH ... WITHSCORES`, best first; `Left` the server's error message. */
  private def scored(args: Seq[String]): Result[Either[String, Seq[(String, Double, Map[String, RedisReply])]]] =
    connection.execute(command("FT.SEARCH", args*)).flatMap {
      case RedisReply.Error(message) if isIndexMissing(message) => Right(Right(Seq.empty))
      case RedisReply.Error(message)                            => Right(Left(message))
      case reply                                                => parse("search")(Right(scoredDocuments(reply)))
    }

  private def result(found: (String, Double, Map[String, RedisReply]), highlighted: Boolean): KeywordSearchResult = {
    val (redisKey, score, fields) = found
    val doc                       = toDocument(redisKey, fields)
    val highlights =
      if (highlighted) fields.get(TermsField).flatMap(_.text).filter(_.contains("<b>")).toSeq else Seq.empty
    KeywordSearchResult(doc.id, doc.content, score, doc.metadata, highlights)
  }

  override def get(id: String): Result[Option[KeywordDocument]] =
    run("get", command("HGETALL", key(id))).flatMap { reply =>
      parse("get")(fieldMap(reply) match {
        case fields if fields.isEmpty => None
        case fields                   => Some(toDocument(key(id), fields))
      })
    }

  override def count(): Result[Long] =
    // TIMEOUT 0: past the server's time limit it would answer with the documents counted so far, as if all (#4444)
    connection
      .execute(command("FT.SEARCH", config.index, "*", "LIMIT", "0", "0", "TIMEOUT", "0", "DIALECT", "2"))
      .flatMap {
        case RedisReply.Error(message) if isIndexMissing(message) => Right(0L)
        case RedisReply.Error(message)                            => Left(refused("count", message))
        case reply                                                => parse("count")(searchTotal(reply))
      }

  override def stats(): Result[KeywordIndexStats] = count().map(total => KeywordIndexStats(totalDocuments = total))

  /** Closes the connection pool when this index created it; a connection passed in belongs to the caller. */
  override def close(): Unit =
    if (ownsConnection) connection.close()

  // ============================================================
  // Index management
  // ============================================================

  /**
   * Creates the index unless it exists, and refuses one that is not a keyword index. Asked on every write, never
   * cached: another process may drop the index (its own `clear()`), and hashes written with no index would be
   * invisible to every search (#3025).
   */
  private def ensureIndex(): Result[Unit] =
    indexExists().flatMap {
      case true => Right(())
      case false =>
        connection.execute(command("FT.CREATE", createIndex(config)*)).flatMap {
          // another writer may have created it between the check and this command: the same outcome
          case RedisReply.Error(message) if !message.toLowerCase(java.util.Locale.ROOT).contains("already exists") =>
            Left(refused("create index", message))
          case _ => Right(())
        }
    }

  /** Refuses an index that is not a keyword index, before a delete; one that does not exist is fine. */
  private def checkIndex(): Result[Unit] = indexExists().map(_ => ())

  /** Whether the index exists: refused with a `ConfigurationError` when it is not a keyword index. */
  private def indexExists(): Result[Boolean] =
    connection.execute(command("FT.INFO", config.index)).flatMap {
      case RedisReply.Error(message) if isIndexMissing(message) => Right(false)
      case RedisReply.Error(message)                            => Left(refused("index info", message))
      case reply if isKeywordIndex(reply)                       => Right(true)
      case _ =>
        Left(
          ConfigurationError(
            s"The Redis index ${config.index} is not a keyword index (is it a RedisVectorStore's?). " +
              "Give RedisKeywordIndex an index of its own."
          )
        )
    }

  private def toDocument(redisKey: String, fields: Map[String, RedisReply]): KeywordDocument =
    KeywordDocument(
      fields.get(IdField).flatMap(_.text).getOrElse(redisKey.stripPrefix(prefix)),
      fields.get(ContentField).flatMap(_.text).getOrElse(""),
      fields.get(MetadataField).flatMap(_.text).map(metadataFrom).getOrElse(Map.empty)
    )
}

object RedisKeywordIndex {

  /** The index a local keyword index uses unless given another. */
  val DefaultIndex: String = "llm4s-keywords"

  private[redis] val IdField: String       = RedisQueries.IdField
  private[redis] val ContentField: String  = RedisQueries.ContentField
  private[redis] val MetadataField: String = RedisQueries.MetadataField
  private[redis] val TermsField: String    = "terms"
  private[redis] val GramsField: String    = "grams"

  private[redis] val Bm25Std: String = "BM25STD"
  private[redis] val Bm25: String    = "BM25"

  /** How many documents one pipeline writes. */
  private[redis] val WriteBatch: Int = 500

  /** `snippetLength` is in characters; the server's `SUMMARIZE` counts words, taken to be this long. */
  private[redis] val CharsPerWord: Int    = 6
  private[redis] val MinSnippetWords: Int = 3

  /** What every key of a keyword index starts with, ahead of its config's prefix: none of a vector store's has it. */
  private[redis] val KeyNamespace: String = "llm4s-keyword-index:"

  /** The prefix of every document's key: [[KeyNamespace]], then the config's [[RedisConfig#effectivePrefix]]. */
  private[redis] def keyPrefix(config: RedisConfig): String = KeyNamespace + config.effectivePrefix

  /** The `FT.CREATE` arguments, after the command name. */
  private[redis] def createIndex(config: RedisConfig): Seq[String] =
    Seq(config.index, "ON", "HASH", "PREFIX", "1", keyPrefix(config), "STOPWORDS", "0", "SCHEMA") ++
      Seq(TermsField, "TEXT") ++
      Seq(GramsField, "TEXT", "NOSTEM") ++
      Seq(RedisQueries.TagsField, "TAG", "SEPARATOR", RedisQueries.Separator, "CASESENSITIVE") ++
      Seq(RedisQueries.KeysField, "TAG", "SEPARATOR", RedisQueries.Separator, "CASESENSITIVE")

  /** Whether an `FT.INFO` reply describes a keyword index: it has a `terms` field and no `VECTOR` field. */
  private[redis] def isKeywordIndex(reply: RedisReply): Boolean = {
    def texts(r: RedisReply): Seq[String] = r match {
      case RedisReply.Arr(items) => items.flatMap(texts)
      case other                 => other.text.toSeq
    }
    val all = texts(reply)
    all.contains(TermsField) && !all.exists(_.equalsIgnoreCase("VECTOR"))
  }

  /** The documents of an `FT.SEARCH ... WITHSCORES` reply: `[total, key, score, [field, value, ...], ...]`. */
  private[redis] def scoredDocuments(reply: RedisReply): Seq[(String, Double, Map[String, RedisReply])] = reply match {
    case RedisReply.Arr(RedisReply.Integer(_) +: rest) =>
      rest
        .grouped(3)
        .collect { case Seq(k, score, fields) =>
          (k.text.getOrElse(""), score.text.map(_.toDouble).getOrElse(0.0), RedisVectorStore.fieldMap(fields))
        }
        .toSeq
    case other => throw new IllegalStateException(s"not a search reply: $other")
  }

  /**
   * An index over `config`'s index with a connection pool of its own, closed by [[RedisKeywordIndex#close]].
   *
   * No command is sent: the index is created on the first write.
   *
   * @return the index, or a [[org.llm4s.error.ConfigurationError]] when [[RedisConfig#validate]] refuses the config
   */
  def apply(config: RedisConfig): Result[RedisKeywordIndex] =
    for {
      valid      <- config.validate
      connection <- JedisConnection(valid)
    } yield new RedisKeywordIndex(valid, connection, ownsConnection = true)

  /** An index over `index` of a local server without authentication (`localhost:6379`). */
  def local(index: String = DefaultIndex): Result[RedisKeywordIndex] =
    apply(RedisConfig(index = index))

  /** An index sending through `connection`, which stays the caller's to close. For the unit tests. */
  private[redis] def apply(config: RedisConfig, connection: RedisConnection): Result[RedisKeywordIndex] =
    config.validate.map(valid => new RedisKeywordIndex(valid, connection, ownsConnection = false))
}
