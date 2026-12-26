package org.llm4s.vectorstore.testkit

import org.llm4s.annotation.Experimental
import org.llm4s.vectorstore.MetadataFilter
import org.llm4s.vectorstore.MetadataFilter._

import java.time.Instant

/**
 * The filter matrix every `VectorStore` and `KeywordIndex` answers alike (#2996, #3000): five records and, for each
 * filter, the ids it selects.
 *
 * The answers are the trait's semantics, written out by hand rather than read from a reference backend: `Equals` and
 * `Contains` are exact and case-sensitive, `Contains` is a literal substring test (`%` and `_` are not wildcards),
 * `HasKey` asks whether the key is present, `Not` keeps a record that lacks the key, and an empty `In` or `Not(All)`
 * selects nothing.
 */
@Experimental
object MetadataFilterMatrix {

  /** One filter and the ids of [[records]] it selects. */
  final case class Case(filter: MetadataFilter, expected: Set[String]) {

    /** Whether the filter contains a `Contains`, which some search engines cannot evaluate. */
    def usesContains: Boolean = MetadataFilterMatrix.usesContains(filter)
  }

  /** Text that is not a time, each a form a store could take for one, or fail on. */
  private val notTimes: Seq[String] = Seq(
    "",
    "-",
    "abc",
    "now",
    "infinity",
    "12.5",
    "1e3",
    "+5",
    " 5",
    "5\n",
    "1_000",
    "0x1F",
    "9223372036854775808",
    "-9223372036854775809",
    "9" * 400,
    "2026-02-30T00:00:00Z",
    "2025-02-29T00:00:00Z",
    "2026-13-01T00:00:00Z",
    "2026-01-01T24:00:00Z",
    "2026-12-31T23:59:60Z",
    "0000-01-01T00:00:00Z",
    "2026-01-01",
    "2026-01-01T00:00Z",
    "2026-01-01T00:00:00",
    "2026-01-01 00:00:00Z",
    "2026-01-01T00:00:00.Z",
    "2026-01-01T00:00:00.1234567890Z",
    "2026-01-01T01:00:00+01:00",
    "2026-01-01T00:00:00-00:00",
    "2026-01-01t00:00:00z",
    "Thu, 01 Jan 2026 00:00:00 GMT"
  )

  private val notTimeKeys: Seq[String] = notTimes.indices.map(i => s"notTime$i")

  /**
   * The records the matrix is evaluated over, as `(id, metadata)`. `size` holds numbers of every length: `5`, 300
   * nines (the longest text read as a number, about 1e300), and a 301-character and a 401-character text, which are
   * not numbers: a very large and a very small value that no store may fail on. `at` and `edge` hold times as epoch
   * milliseconds and as ISO-8601 text side by side, and in `r4` text that only looks like one: 30 February, and a
   * number one past the largest `Long`. `r4` also holds one key for each other text that is not a time.
   */
  val records: Seq[(String, Map[String, String])] = Seq(
    "r1" -> Map(
      "lang" -> "en",
      "path" -> "a_b",
      "type" -> "doc",
      "rank" -> "10",
      "size" -> "5",
      "at"   -> "1767225600000",
      "edge" -> "1969-12-31T23:59:59.999999Z"
    ),
    "r2" -> Map(
      "lang" -> "fr",
      "path" -> "axb",
      "rank" -> "9",
      "size" -> "9" * 301,
      "at"   -> "2026-01-01T00:00:00.000999Z",
      "edge" -> "2026-01-01T00:00:00+00:00"
    ),
    "r3" -> Map(
      "path" -> "A_B",
      "type" -> "code",
      "rank" -> "-2.5",
      "size" -> ("0." + "0" * 398 + "1"),
      "at"   -> "-1",
      "edge" -> "9999-12-31T23:59:59.999999999Z"
    ),
    "r4" -> (Map(
      "lang" -> "en",
      "tag"  -> "50%",
      "rank" -> "abc",
      "size" -> "9" * 300,
      "at"   -> "2026-02-30T00:00:00Z",
      "edge" -> "9223372036854775808"
    ) ++ notTimeKeys.zip(notTimes)),
    "r5" -> Map.empty
  )

  /** Every id of [[records]]. */
  val allIds: Set[String] = records.map(_._1).toSet

  /** The filters and the ids each selects. */
  val cases: Seq[Case] = Seq(
    Case(All, allIds),
    Case(Equals("lang", "en"), Set("r1", "r4")),
    Case(Equals("path", "a_b"), Set("r1")),
    Case(Not(Equals("lang", "en")), Set("r2", "r3", "r5")),
    Case(Contains("path", "a_b"), Set("r1")),
    Case(Contains("path", "_"), Set("r1", "r3")),
    Case(Contains("path", "A_B"), Set("r3")),
    Case(Contains("tag", "%"), Set("r4")),
    Case(Not(Contains("path", "x")), Set("r1", "r3", "r4", "r5")),
    Case(HasKey("type"), Set("r1", "r3")),
    Case(Not(HasKey("lang")), Set("r3", "r5")),
    Case(In("lang", Set.empty), Set.empty),
    Case(Not(In("lang", Set.empty)), allIds),
    Case(In("lang", Set("en", "fr")), Set("r1", "r2", "r4")),
    Case(Not(In("lang", Set("fr"))), Set("r1", "r3", "r4", "r5")),
    Case(Not(All), Set.empty),
    Case(And(Equals("lang", "en"), HasKey("type")), Set("r1")),
    Case(Or(Equals("lang", "fr"), Not(HasKey("lang"))), Set("r2", "r3", "r5")),
    Case(And(HasKey("path"), Not(Contains("path", "x"))), Set("r1", "r3")),
    Case(Not(And(Equals("lang", "en"), HasKey("type"))), Set("r2", "r3", "r4", "r5")),
    Case(Or(And(Equals("lang", "en"), Contains("tag", "%")), Equals("type", "code")), Set("r3", "r4"))
  )

  /**
   * The range filters (`Gt`, `Gte`, `Lt`, `Lte`) and the ids they select, over the `rank` of [[records]]: `10`,
   * `9`, `-2.5`, `abc` and none. A store that compares numbers selects exactly these; one that does not refuses them
   * (`VectorStoreContract.supportsRanges`). `10` is above `9` as a number but below it as text, `abc` and a missing
   * key are never in range, and so `Not` keeps them.
   */
  val rangeCases: Seq[Case] = Seq(
    Case(Gt("rank", 9), Set("r1")),
    Case(Gte("rank", 9), Set("r1", "r2")),
    Case(Lt("rank", 9), Set("r3")),
    Case(Lte("rank", 9), Set("r2", "r3")),
    Case(Gt("rank", -3), Set("r1", "r2", "r3")),
    Case(Lt("rank", -2.5), Set.empty),
    Case(Lte("rank", -2.5), Set("r3")),
    Case(between("rank", -3, 9), Set("r2", "r3")),
    Case(Gt("lang", 0), Set.empty),
    Case(Lt("missing", 100), Set.empty),
    Case(Gt("rank", Double.NaN), Set.empty),
    Case(Not(Gt("rank", 9)), Set("r2", "r3", "r4", "r5")),
    Case(Not(Gt("rank", Double.NaN)), allIds),
    Case(And(Gte("rank", 9), Equals("lang", "fr")), Set("r2")),
    Case(Or(Gt("rank", 9), Equals("type", "code")), Set("r1", "r3")),
    Case(Gt("size", 1), Set("r1", "r4")),
    Case(Gt("size", 1e299), Set("r4")),
    Case(Lt("size", 1), Set.empty),
    Case(Not(Gt("size", 1)), Set("r2", "r3", "r5"))
  )

  private val newYear: Instant = Instant.parse("2026-01-01T00:00:00Z")

  /** Holds for every value read as a time, whatever the time. */
  private def anyTime(key: String): MetadataFilter = Or(before(key, newYear), CompareTime(key, Comparison.Gte, newYear))

  /**
   * The time filters (`CompareTime`) and the ids they select, over `at` and `edge` of [[records]]. A store that
   * compares times selects exactly these; one that does not refuses them (`VectorStoreContract.supportsTimes`).
   * `at` is New Year 2026 in `r1` (milliseconds) and `r2` (ISO text, with microseconds that are cut off), and one
   * millisecond before 1970 in `r3`. `edge` is that last millisecond of 1969 again in `r1`, as ISO text, New Year 2026
   * in `r2` and the end of the year 9999 in `r3`. A value that is not a time is like a missing key, so `Not` keeps it.
   */
  val timeCases: Seq[Case] = Seq(
    Case(CompareTime("at", Comparison.Gt, newYear), Set.empty),
    Case(CompareTime("at", Comparison.Gte, newYear), Set("r1", "r2")),
    Case(CompareTime("at", Comparison.Lt, newYear), Set("r3")),
    Case(CompareTime("at", Comparison.Lte, newYear), Set("r1", "r2", "r3")),
    Case(after("at", newYear.minusMillis(1)), Set("r1", "r2")),
    Case(after("at", Instant.ofEpochMilli(-2)), Set("r1", "r2", "r3")),
    Case(after("at", Instant.ofEpochMilli(-1)), Set("r1", "r2")),
    Case(before("at", Instant.EPOCH), Set("r3")),
    Case(between("at", newYear, newYear), Set("r1", "r2")),
    Case(between("at", Instant.ofEpochMilli(-1), Instant.EPOCH), Set("r3")),
    Case(between("edge", Instant.ofEpochMilli(-1), Instant.ofEpochMilli(-1)), Set("r1")),
    Case(CompareTime("edge", Comparison.Gte, newYear), Set("r2", "r3")),
    Case(after("edge", Instant.parse("9999-12-31T23:59:59.998Z")), Set("r3")),
    Case(after("edge", Instant.parse("9999-12-31T23:59:59.999Z")), Set.empty),
    Case(before("at", Instant.MAX), Set("r1", "r2", "r3")),
    Case(after("at", Instant.MIN), Set("r1", "r2", "r3")),
    Case(after("at", Instant.MAX), Set.empty),
    Case(before("at", Instant.MIN), Set.empty),
    Case(after("rank", Instant.ofEpochMilli(9)), Set("r1")),
    Case(anyTime("lang"), Set.empty),
    Case(anyTime("missing"), Set.empty),
    Case(Not(CompareTime("at", Comparison.Gte, newYear)), Set("r3", "r4", "r5")),
    Case(Not(anyTime("at")), Set("r4", "r5")),
    Case(Not(anyTime("missing")), allIds),
    Case(And(CompareTime("at", Comparison.Gte, newYear), Equals("lang", "fr")), Set("r2")),
    Case(And(CompareTime("at", Comparison.Gte, newYear), Gt("rank", 9)), Set("r1")),
    Case(Or(before("at", Instant.EPOCH), Equals("type", "doc")), Set("r1", "r3")),
    Case(And(Not(after("at", Instant.EPOCH)), HasKey("at")), Set("r3", "r4")),
    Case(Not(And(Not(before("at", newYear)), Or(HasKey("tag"), HasKey("lang")))), Set("r3", "r5")),
    Case(Not(notTimeKeys.map(anyTime).reduce(Or(_, _))), allIds)
  ) ++ notTimeKeys.map(key => Case(anyTime(key), Set.empty))

  private def usesContains(filter: MetadataFilter): Boolean = filter match {
    case _: Contains => true
    case And(l, r)   => usesContains(l) || usesContains(r)
    case Or(l, r)    => usesContains(l) || usesContains(r)
    case Not(f)      => usesContains(f)
    case _           => false
  }
}
