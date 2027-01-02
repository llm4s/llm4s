package org.llm4s.vectorstore

import org.llm4s.error.ValidationError
import org.llm4s.types.Result

import java.time.Instant

/**
 * Low-level vector storage abstraction for RAG and semantic search.
 *
 * VectorStore provides a backend-agnostic interface for storing and
 * searching vector embeddings. Implementations can be SQLite, pgvector,
 * Qdrant, Milvus, Pinecone, or any other vector database.
 *
 * This is the foundation layer - higher-level abstractions like
 * MemoryStore can build on top of VectorStore for domain-specific
 * functionality.
 *
 * Key design principles:
 * - Backend-agnostic: Same interface for all vector databases
 * - Minimal API: Focus on core vector operations
 * - Composable: Can be wrapped with additional functionality
 * - Type-safe: Uses Result[A] for error handling
 */
trait VectorStore {

  /**
   * Store a vector record.
   *
   * If a record with the same ID exists, it will be replaced.
   *
   * @param record The record to store
   * @return Success or error
   */
  def upsert(record: VectorRecord): Result[Unit]

  /**
   * Store multiple vector records in a batch.
   *
   * More efficient than individual upserts for bulk operations.
   *
   * @param records The records to store
   * @return Success or error
   */
  def upsertBatch(records: Seq[VectorRecord]): Result[Unit]

  /**
   * Search for similar vectors using cosine similarity.
   *
   * @param queryVector The query embedding
   * @param topK Number of results to return
   * @param filter Optional metadata filter
   * @return Matching records with similarity scores
   */
  def search(
    queryVector: Array[Float],
    topK: Int = 10,
    filter: Option[MetadataFilter] = None
  ): Result[Seq[ScoredRecord]]

  /**
   * Retrieve a record by its ID.
   *
   * @param id The record identifier
   * @return The record if found
   */
  def get(id: String): Result[Option[VectorRecord]]

  /**
   * Retrieve multiple records by their IDs.
   *
   * @param ids The record identifiers
   * @return The found records (missing IDs are silently skipped)
   */
  def getBatch(ids: Seq[String]): Result[Seq[VectorRecord]]

  /**
   * Delete a record by its ID.
   *
   * @param id The record identifier
   * @return Success or error
   */
  def delete(id: String): Result[Unit]

  /**
   * Delete multiple records by their IDs.
   *
   * @param ids The record identifiers
   * @return Success or error
   */
  def deleteBatch(ids: Seq[String]): Result[Unit]

  /**
   * Delete all records with IDs starting with the given prefix.
   *
   * @param prefix The ID prefix to match
   * @return Number of records deleted
   */
  def deleteByPrefix(prefix: String): Result[Long]

  /**
   * Delete all records matching a metadata filter.
   *
   * @param filter The metadata filter
   * @return Number of records deleted
   */
  def deleteByFilter(filter: MetadataFilter): Result[Long]

  /**
   * Count total records in the store.
   *
   * @param filter Optional metadata filter
   * @return Record count
   */
  def count(filter: Option[MetadataFilter] = None): Result[Long]

  /**
   * List records with pagination.
   *
   * @param limit Maximum records to return
   * @param offset Number of records to skip
   * @param filter Optional metadata filter
   * @return Records in insertion order, oldest first; a record written again counts from its latest write. Every
   *         backend in llm4s keeps this order, breaking ties stably so pages neither repeat nor skip a record (#3025).
   */
  def list(
    limit: Int = 100,
    offset: Int = 0,
    filter: Option[MetadataFilter] = None
  ): Result[Seq[VectorRecord]]

  /**
   * Clear all records from the store.
   *
   * @return Success or error
   */
  def clear(): Result[Unit]

  /**
   * Get statistics about the vector store.
   *
   * @return Store statistics
   */
  def stats(): Result[VectorStoreStats]

  /**
   * Close the store and release resources.
   */
  def close(): Unit
}

/**
 * A record stored in the vector store.
 *
 * @param id Unique identifier for the record
 * @param embedding The vector embedding
 * @param content Optional text content (for display/debugging)
 * @param metadata Key-value metadata for filtering
 */
final case class VectorRecord(
  id: String,
  embedding: Array[Float],
  content: Option[String] = None,
  metadata: Map[String, String] = Map.empty
) {

  /**
   * Get a metadata value.
   */
  def getMetadata(key: String): Option[String] = metadata.get(key)

  /**
   * Add or update metadata.
   */
  def withMetadata(key: String, value: String): VectorRecord =
    copy(metadata = metadata + (key -> value))

  /**
   * Add multiple metadata entries.
   */
  def withMetadata(entries: Map[String, String]): VectorRecord =
    copy(metadata = metadata ++ entries)

  /**
   * Get embedding dimensionality.
   */
  def dimensions: Int = embedding.length

  override def equals(other: Any): Boolean = other match {
    case that: VectorRecord =>
      id == that.id &&
      java.util.Arrays.equals(embedding, that.embedding) &&
      content == that.content &&
      metadata == that.metadata
    case _ => false
  }

  override def hashCode(): Int = {
    val state = Seq(id, java.util.Arrays.hashCode(embedding), content, metadata)
    state.map(_.hashCode()).foldLeft(0)((a, b) => 31 * a + b)
  }
}

object VectorRecord {

  /**
   * Create a record with auto-generated ID.
   */
  def create(
    embedding: Array[Float],
    content: Option[String] = None,
    metadata: Map[String, String] = Map.empty
  ): VectorRecord =
    VectorRecord(
      id = java.util.UUID.randomUUID().toString,
      embedding = embedding,
      content = content,
      metadata = metadata
    )
}

/**
 * A record with its similarity score from a search.
 *
 * @param record The vector record
 * @param score Similarity score (0.0 to 1.0, higher is more similar)
 */
final case class ScoredRecord(
  record: VectorRecord,
  score: Double
) {
  require(score >= 0.0 && score <= 1.0, s"Score must be between 0.0 and 1.0, got: $score")
}

object ScoredRecord {

  /**
   * Ordering by score (descending).
   */
  implicit val byScoreDescending: Ordering[ScoredRecord] =
    Ordering.by[ScoredRecord, Double](_.score).reverse
}

/**
 * Filter for metadata-based queries.
 */
sealed trait MetadataFilter

object MetadataFilter {

  /**
   * Match all records.
   */
  case object All extends MetadataFilter

  /**
   * Match records where metadata key equals value.
   */
  final case class Equals(key: String, value: String) extends MetadataFilter

  /**
   * Match records where metadata key contains substring.
   */
  final case class Contains(key: String, substring: String) extends MetadataFilter

  /**
   * Match records that have a metadata key.
   */
  final case class HasKey(key: String) extends MetadataFilter

  /**
   * Match records where metadata key is in a set of values.
   */
  final case class In(key: String, values: Set[String]) extends MetadataFilter

  /**
   * Combine filters with AND logic.
   */
  final case class And(left: MetadataFilter, right: MetadataFilter) extends MetadataFilter

  /**
   * Combine filters with OR logic.
   */
  final case class Or(left: MetadataFilter, right: MetadataFilter) extends MetadataFilter

  /**
   * Negate a filter.
   */
  final case class Not(filter: MetadataFilter) extends MetadataFilter

  /**
   * Match records where the metadata value of `key`, read as a number, is greater than `value`.
   *
   * A value is a number when it is an optional minus sign and digits with at most one decimal point, in at most 300
   * characters (`10`, `-2.5`, `.5`); there is no `+`, exponent, space or thousands separator. A record whose value is not a number, or that has
   * no such key, does not match, so `Not(Gt(...))` keeps it, as `Not(Equals(...))` keeps a record without the key.
   * Numbers are compared as doubles. A `value` that is NaN or infinite matches nothing.
   */
  final case class Gt(key: String, value: Double) extends MetadataFilter

  /** Like [[Gt]], for a metadata value greater than or equal to `value`. */
  final case class Gte(key: String, value: Double) extends MetadataFilter

  /** Like [[Gt]], for a metadata value less than `value`. */
  final case class Lt(key: String, value: Double) extends MetadataFilter

  /** Like [[Gt]], for a metadata value less than or equal to `value`. */
  final case class Lte(key: String, value: Double) extends MetadataFilter

  /** Match records whose metadata value of `key`, read as a number, is from `from` to `to`, both included. */
  def between(key: String, from: Double, to: Double): MetadataFilter = And(Gte(key, from), Lte(key, to))

  /** How a [[CompareInteger]] or a [[CompareTime]] compares the metadata value, on the left, with its bound. */
  enum Comparison(private[llm4s] val sql: String) {
    case Gt  extends Comparison(">")
    case Gte extends Comparison(">=")
    case Lt  extends Comparison("<")
    case Lte extends Comparison("<=")
  }

  /**
   * Match records where the metadata value of `key`, read as an integer, compares with `value` as `op` asks:
   * `CompareInteger("revision", Comparison.Gt, 9007199254740992L)`.
   *
   * Every `Long` is compared exactly. [[Gt]], [[Gte]], [[Lt]] and [[Lte]] compare doubles, which cannot tell some
   * integers beyond 2^53 (about 9 * 10^15) apart; use those for a value that may have decimals.
   *
   * A value is an integer when it is digits, with an optional minus sign, that fit in a `Long`; `007` is 7. `7.0`,
   * `+7`, `1e3`, a larger number, any other text and a missing key are not: no comparison matches them, so
   * `Not(CompareInteger(...))` keeps the record, as `Not(Equals(...))` keeps one without the key.
   *
   * The SQLite and PostgreSQL stores run it. Any other store refuses it with a
   * [[org.llm4s.error.ValidationError]].
   */
  final case class CompareInteger(key: String, op: Comparison, value: Long) extends MetadataFilter

  /**
   * Match records where the metadata value of `key`, read as a time, compares with `value` as `op` asks:
   * `CompareTime("lastModified", Comparison.Gte, cutoff)`. [[after]], [[before]] and `between` are shorter forms.
   *
   * A value is a time in either of two forms, and one store may hold both:
   *  - epoch milliseconds: digits, with an optional minus sign, that fit in a `Long`. The file, URL, S3 and
   *    crawler loaders store `lastModified` so. Epoch seconds are not supported: they would be read as a date in 1970;
   *  - UTC ISO-8601 text: `2026-12-26T07:26:49Z`, with one to nine decimals of a second if any, and `Z` or `+00:00`.
   *
   * Any other text, an impossible date such as `2026-02-30T00:00:00Z` and a missing key are not times: no comparison
   * matches them, so `Not(CompareTime(...))` keeps the record, as `Not(Equals(...))` keeps one without the key. Both
   * sides are compared in whole milliseconds; anything finer is cut off.
   *
   * The SQLite stores run it, and the PostgreSQL ones on PostgreSQL 16 or later. Any other store or server refuses it
   * with a [[org.llm4s.error.ValidationError]].
   */
  final case class CompareTime(key: String, op: Comparison, value: Instant) extends MetadataFilter

  /**
   * Match records where the metadata value of `key`, read as a list, holds at least one of `values`:
   * `ContainsAny("tags", Set("scala", "java"))`. An empty `values` matches nothing, as an empty [[In]] does.
   *
   * A value is a list when it is a JSON array, such as `["scala","python"]`, and its strings are the elements; a number,
   * an object, `null` or a list inside it is not one. Elements are compared whole and case-sensitively, whereas
   * [[Contains]] looks for a substring of the stored text: `Contains("tags", "java")` also matches `["javascript"]`.
   *
   * Any other text and a missing key are not lists, and nor is an array with more than 500 `[` and `{` in its text, or
   * one longer than 10,000,000 characters. No list filter matches them, so `Not(ContainsAny(...))` keeps the record, as
   * `Not(Equals(...))` keeps one without the key.
   *
   * The SQLite stores run it, and the PostgreSQL ones on PostgreSQL 16 or later. Any other store or server refuses it
   * with a [[org.llm4s.error.ValidationError]].
   */
  final case class ContainsAny(key: String, values: Set[String]) extends MetadataFilter

  /** Like [[ContainsAny]], for a list that holds every one of `values`. An empty `values` matches every list. */
  final case class ContainsAll(key: String, values: Set[String]) extends MetadataFilter

  /** Match records whose metadata value of `key`, read as a time ([[CompareTime]]), is later than `time`. */
  def after(key: String, time: Instant): MetadataFilter = CompareTime(key, Comparison.Gt, time)

  /** Match records whose metadata value of `key`, read as a time ([[CompareTime]]), is earlier than `time`. */
  def before(key: String, time: Instant): MetadataFilter = CompareTime(key, Comparison.Lt, time)

  /** Match records whose metadata value of `key`, read as a time ([[CompareTime]]), is from `from` to `to`, both included. */
  def between(key: String, from: Instant, to: Instant): MetadataFilter =
    And(CompareTime(key, Comparison.Gte, from), CompareTime(key, Comparison.Lte, to))

  /** Whether `filter` holds a [[Gt]], [[Gte]], [[Lt]] or [[Lte]]. */
  private[llm4s] def usesRange(filter: MetadataFilter): Boolean = holds(filter) {
    case _: Gt | _: Gte | _: Lt | _: Lte => true
    case _                               => false
  }

  /** Whether `filter` holds a [[CompareInteger]]. */
  private[llm4s] def usesInteger(filter: MetadataFilter): Boolean = holds(filter) {
    case _: CompareInteger => true
    case _                 => false
  }

  /** Whether `filter` holds a [[CompareTime]]. */
  private[llm4s] def usesTime(filter: MetadataFilter): Boolean = holds(filter) {
    case _: CompareTime => true
    case _              => false
  }

  /** Whether `filter` holds a [[ContainsAny]] or a [[ContainsAll]]. */
  private[llm4s] def usesList(filter: MetadataFilter): Boolean = holds(filter) {
    case _: ContainsAny | _: ContainsAll => true
    case _                               => false
  }

  /**
   * The error of a store that cannot compare numbers or times or read lists, for a filter that asks it to: such a store
   * refuses the filter, and never runs it without the condition.
   */
  private[llm4s] def refuseComparisons(store: String, filter: Option[MetadataFilter]): Option[ValidationError] =
    Option.when(filter.exists(f => usesRange(f) || usesInteger(f) || usesTime(f) || usesList(f)))(
      ValidationError(
        "filter",
        s"$store does not compare numbers or times, or read lists, in a filter yet: " +
          "Gt, Gte, Lt, Lte, CompareInteger, CompareTime, ContainsAny and ContainsAll are refused"
      )
    )

  /** Whether `leaf` holds for `filter` or, through `And`, `Or` and `Not`, for a filter inside it. */
  private def holds(filter: MetadataFilter)(leaf: MetadataFilter => Boolean): Boolean = leaves(filter).exists(leaf)

  /**
   * The conditions in `filter`, left to right: every filter in it that is not an `And`, `Or` or `Not`. They are found
   * with a list of the filters still to read, never by recursion, so a filter of any depth is read (#4682).
   */
  private[llm4s] def leaves(filter: MetadataFilter): Vector[MetadataFilter] = {
    val found   = Vector.newBuilder[MetadataFilter]
    var pending = List(filter)
    while (pending.nonEmpty) {
      val next = pending.head
      pending = pending.tail
      next match {
        case And(left, right) => pending = left :: right :: pending
        case Or(left, right)  => pending = left :: right :: pending
        case Not(inner)       => pending = inner :: pending
        case leaf             => found += leaf
      }
    }
    found.result()
  }

  /** The depth up to which [[balanced]] returns a filter as it is: no store's rendering comes near the stack's limit. */
  private[llm4s] val BalancedDepth: Int = 64

  /**
   * `filter`, as deep as a store's recursive rendering can take (#4682). A filter at most [[BalancedDepth]] deep is
   * returned as it is. A deeper one has each chain of `And` (and each of `Or`) rebuilt as a balanced tree of the same
   * conditions in the same order, so `filters.reduce(And(_, _))` over 10,000 conditions is 14 deep rather than
   * 10,000, and a `Not` of a `Not` is dropped. Both give the same matches. Only operators that alternate thousands of
   * times, which no chain of conditions does, stay as deep as they were.
   */
  private[llm4s] def balanced(filter: MetadataFilter): MetadataFilter =
    if (depth(filter) <= BalancedDepth) filter else rebalanced(filter)

  /** How many filters deep `filter` is, found without recursion. */
  private def depth(filter: MetadataFilter): Int = {
    var deepest = 0
    var pending = List(filter -> 1)
    while (pending.nonEmpty) {
      val (next, at) = pending.head
      pending = pending.tail
      deepest = math.max(deepest, at)
      next match {
        case And(left, right) => pending = (left -> (at + 1)) :: (right -> (at + 1)) :: pending
        case Or(left, right)  => pending = (left -> (at + 1)) :: (right -> (at + 1)) :: pending
        case Not(inner)       => pending = (inner -> (at + 1)) :: pending
        case _                =>
      }
    }
    deepest
  }

  private def rebalanced(filter: MetadataFilter): MetadataFilter = filter match {
    case _: And => tree(chain(filter, and = true).map(rebalanced), And(_, _))
    case _: Or  => tree(chain(filter, and = false).map(rebalanced), Or(_, _))
    case Not(_) =>
      // NOT NOT x is x: count the Nots of a run without recursion
      var inner = filter
      var nots  = 0
      while (inner.isInstanceOf[Not]) {
        inner = inner.asInstanceOf[Not].filter
        nots += 1
      }
      if (nots % 2 == 0) rebalanced(inner) else Not(rebalanced(inner))
    case leaf => leaf
  }

  /** The operands of the chain of `And` (or of `Or`) at the top of `filter`, left to right, found without recursion. */
  private def chain(filter: MetadataFilter, and: Boolean): Vector[MetadataFilter] = {
    val found   = Vector.newBuilder[MetadataFilter]
    var pending = List(filter)
    while (pending.nonEmpty) {
      val next = pending.head
      pending = pending.tail
      next match {
        case And(left, right) if and => pending = left :: right :: pending
        case Or(left, right) if !and => pending = left :: right :: pending
        case operand                 => found += operand
      }
    }
    found.result()
  }

  /** `operands` joined by `join` as a balanced tree, in order. */
  private def tree(
    operands: Vector[MetadataFilter],
    join: (MetadataFilter, MetadataFilter) => MetadataFilter
  ): MetadataFilter =
    if (operands.size == 1) operands.head
    else {
      val (left, right) = operands.splitAt(operands.size / 2)
      join(tree(left, join), tree(right, join))
    }

  /**
   * DSL for building filters.
   */
  implicit class FilterOps(val filter: MetadataFilter) extends AnyVal {
    def and(other: MetadataFilter): MetadataFilter = And(filter, other)
    def or(other: MetadataFilter): MetadataFilter  = Or(filter, other)
    def unary_! : MetadataFilter                   = Not(filter)
  }
}

/**
 * Statistics about a vector store.
 *
 * @param totalRecords Total number of records
 * @param dimensions Set of embedding dimensions in the store
 * @param sizeBytes Approximate size in bytes (if available)
 */
final case class VectorStoreStats(
  totalRecords: Long,
  dimensions: Set[Int] = Set.empty,
  sizeBytes: Option[Long] = None
) {

  /**
   * Check if store is empty.
   */
  def isEmpty: Boolean = totalRecords == 0

  /**
   * Human-readable size.
   */
  def formattedSize: String = sizeBytes match {
    case Some(bytes) if bytes >= 1024 * 1024 * 1024 => inUnit(bytes / (1024.0 * 1024 * 1024), "GB")
    case Some(bytes) if bytes >= 1024 * 1024        => inUnit(bytes / (1024.0 * 1024), "MB")
    case Some(bytes) if bytes >= 1024               => inUnit(bytes / 1024.0, "KB")
    case Some(bytes)                                => s"$bytes bytes"
    case None                                       => "unknown"
  }

  /** `1.50 KB`: two decimals, with `.` and ASCII digits whatever the default locale is. */
  private def inUnit(size: Double, unit: String): String =
    "%.2f %s".formatLocal(java.util.Locale.ROOT, size, unit)
}
