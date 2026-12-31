package org.llm4s.vectorstore.chroma

import org.llm4s.error.ValidationError
import org.llm4s.types.Result
import org.llm4s.vectorstore.{ MetadataFilter, VectorRecord }

/**
 * Metadata encoding and [[org.llm4s.vectorstore.MetadataFilter]] translation for Chroma REST API v2.
 *
 * Every stored record carries two internal metadata keys:
 *  - `_llm4s_seq`: monotonic write sequence number so `list` returns insertion order even after re-upserts;
 *  - `_llm4s_has_content`: `"1"` or `"0"` so `content = None` and `content = Some("")` round-trip faithfully.
 *
 * These internal keys also guarantee Chroma never receives an empty metadata object (`{}`), which Chroma rejects.
 * User metadata keys starting with `_llm4s_` or equal to `chroma:document` are refused with a
 * [[org.llm4s.error.ValidationError]] in both writes and filters.
 */
private[chroma] object ChromaQueries {

  val ReservedPrefix: String    = "_llm4s_"
  val ChromaDocumentKey: String = "chroma:document"
  val SeqField: String          = "_llm4s_seq"
  val HasContentField: String   = "_llm4s_has_content"

  def isReservedKey(key: String): Boolean =
    key.startsWith(ReservedPrefix) || key == ChromaDocumentKey

  /** Result of translating a [[org.llm4s.vectorstore.MetadataFilter]] to a Chroma `where` clause. */
  enum Query {
    case Everything
    case Nothing
    case Where(expr: ujson.Obj)
  }

  /**
   * Translates `filter` into a Chroma `where` clause, pushing negations down via De Morgan's laws.
   *
   * Supported: `All`, `Equals`, `In` (including empty), `And`, `Or`, and `Not` over those (`$ne` and `$nin` match
   * missing keys in Chroma 1.x). Refused with `ValidationError`: `HasKey`, `Contains`, `Gt`, `Gte`, `Lt`, `Lte`,
   * `CompareInteger`, `CompareTime`, `ContainsAny`, and `ContainsAll`.
   */
  def translate(filter: MetadataFilter): Result[Query] =
    MetadataFilter.refuseComparisons("Chroma", Some(filter)) match {
      case Some(err) => Left(err)
      case None      => translateInner(filter)
    }

  def translate(filter: Option[MetadataFilter]): Result[Query] =
    filter.fold[Result[Query]](Right(Query.Everything))(translate)

  private def checkFilterKey(key: String): Result[Unit] =
    if (isReservedKey(key))
      Left(ValidationError("filter", s"metadata key '$key' is reserved and cannot be used in filters"))
    else Right(())

  private def translateInner(filter: MetadataFilter): Result[Query] = {
    import MetadataFilter.*
    import Query.*
    filter match {
      case All => Right(Everything)
      case Equals(key, value) =>
        checkFilterKey(key).map(_ => Where(ujson.Obj(key -> ujson.Obj("$eq" -> ujson.Str(value)))))
      case In(key, values) if values.isEmpty =>
        checkFilterKey(key).map(_ => Nothing)
      case In(key, values) =>
        checkFilterKey(key).map(_ =>
          Where(ujson.Obj(key -> ujson.Obj("$in" -> ujson.Arr.from(values.toSeq.sorted.map(ujson.Str(_))))))
        )
      case And(left, right) =>
        for {
          l <- translateInner(left)
          r <- translateInner(right)
        } yield (l, r) match {
          case (Nothing, _) | (_, Nothing) => Nothing
          case (Everything, other)         => other
          case (other, Everything)         => other
          case (Where(a), Where(b))        => Where(ujson.Obj("$and" -> ujson.Arr(a, b)))
        }
      case Or(left, right) =>
        for {
          l <- translateInner(left)
          r <- translateInner(right)
        } yield (l, r) match {
          case (Everything, _) | (_, Everything) => Everything
          case (Nothing, other)                  => other
          case (other, Nothing)                  => other
          case (Where(a), Where(b))              => Where(ujson.Obj("$or" -> ujson.Arr(a, b)))
        }
      case Not(inner) => translateNot(inner)
      case _: HasKey =>
        Left(
          ValidationError(
            "filter",
            "Chroma does not support HasKey metadata filters (no $exists operator in Chroma where clauses)"
          )
        )
      case _: Contains =>
        Left(
          ValidationError(
            "filter",
            "Chroma does not support Contains substring filters on metadata ($contains only applies to array metadata or document text)"
          )
        )
      case other =>
        Left(ValidationError("filter", s"Chroma does not support metadata filter: ${other.getClass.getSimpleName}"))
    }
  }

  private def translateNot(inner: MetadataFilter): Result[Query] = {
    import MetadataFilter.*
    import Query.*
    inner match {
      case All => Right(Nothing)
      case Equals(key, value) =>
        checkFilterKey(key).map(_ => Where(ujson.Obj(key -> ujson.Obj("$ne" -> ujson.Str(value)))))
      case In(key, values) if values.isEmpty =>
        checkFilterKey(key).map(_ => Everything)
      case In(key, values) =>
        checkFilterKey(key).map(_ =>
          Where(ujson.Obj(key -> ujson.Obj("$nin" -> ujson.Arr.from(values.toSeq.sorted.map(ujson.Str(_))))))
        )
      case And(left, right) => translateInner(Or(Not(left), Not(right)))
      case Or(left, right)  => translateInner(And(Not(left), Not(right)))
      case Not(nested)      => translateInner(nested)
      case other            => translateInner(other)
    }
  }

  /** Rejects user metadata keys that collide with internal `_llm4s_` keys or Chroma's `chroma:document`. */
  def validateMetadata(metadata: Map[String, String]): Result[Unit] =
    metadata.keys.find(isReservedKey) match {
      case Some(key) if key == ChromaDocumentKey =>
        Left(ValidationError("metadata", s"metadata key '$key' is reserved by Chroma"))
      case Some(key) =>
        Left(ValidationError("metadata", s"metadata key '$key' uses the reserved prefix '$ReservedPrefix'"))
      case None => Right(())
    }

  /**
   * Encodes a record's user metadata plus internal tracking keys for Chroma upsert.
   *
   * Keys in `removedKeys` are emitted as JSON `null` so Chroma's merging upsert deletes them in the same request.
   */
  def encodeMetadata(
    metadata: Map[String, String],
    content: Option[String],
    seq: Long,
    removedKeys: Set[String] = Set.empty
  ): Result[ujson.Obj] =
    validateMetadata(metadata).map { _ =>
      val userEntries = metadata.toSeq.sortBy(_._1).map { case (k, v) => k -> (ujson.Str(v): ujson.Value) }
      val nullEntries = removedKeys.toSeq.sorted.map(k => k -> (ujson.Null: ujson.Value))
      val entries = userEntries ++ nullEntries ++ Seq(
        SeqField        -> ujson.Num(seq.toDouble),
        HasContentField -> ujson.Str(if (content.isDefined) "1" else "0")
      )
      ujson.Obj.from(entries)
    }

  /** Reads a record back from Chroma fields, stripping internal `_llm4s_` keys and restoring `content`. */
  def decodeRecord(
    id: String,
    embedding: Array[Float],
    document: Option[String],
    metadata: Option[ujson.Obj]
  ): (VectorRecord, Long) = {
    val fields = metadata.map(_.value).getOrElse(scala.collection.mutable.LinkedHashMap.empty[String, ujson.Value])
    val seq    = fields.get(SeqField).collect { case ujson.Num(n) => n.toLong }.getOrElse(0L)
    val content = fields.get(HasContentField).collect { case ujson.Str(s) => s } match {
      case Some("0") => None
      case _         => document
    }
    val userMeta = fields.iterator
      .filterNot { case (k, _) => k.startsWith(ReservedPrefix) }
      .map {
        case (k, ujson.Str(v)) => k -> v
        case (k, ujson.Null)   => k -> ""
        case (k, other)        => k -> ujson.write(other)
      }
      .toMap
    (VectorRecord(id, embedding, content, userMeta), seq)
  }
}
