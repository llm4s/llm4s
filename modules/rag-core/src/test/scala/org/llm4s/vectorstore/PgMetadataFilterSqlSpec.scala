package org.llm4s.vectorstore

import org.llm4s.vectorstore.MetadataFilter._
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.time.Instant

/**
 * The SQL the Postgres stores send for each [[MetadataFilter]] (#2996). The `@Docker` contract suites and
 * `PgMetadataFilterParitySpec` in `modules/it` run it against Postgres, against the answers of `MetadataFilterMatrix`.
 */
class PgMetadataFilterSqlSpec extends AnyWordSpec with Matchers {

  "PgMetadataFilterSql" should {
    "make every leaf two-valued, so Not keeps a record without the key" in {
      PgMetadataFilterSql(Not(Equals("lang", "en"))) shouldBe
        ("NOT (COALESCE(metadata->>? = ?, FALSE))", Seq("lang", "en"))
    }

    "test Contains with strpos, passing the substring unchanged" in {
      PgMetadataFilterSql(Contains("path", "a_b%")) shouldBe
        ("COALESCE(strpos(metadata->>?, ?) > 0, FALSE)", Seq("path", "a_b%"))
    }

    "test HasKey with jsonb_exists, which has no ? for pgjdbc to read as a placeholder" in {
      val (sql, params) = PgMetadataFilterSql(HasKey("type"))
      sql shouldBe "jsonb_exists(metadata, ?)"
      sql.count(_ == '?') shouldBe params.size
    }

    "match nothing for an empty In and for Not(All)" in {
      PgMetadataFilterSql(In("lang", Set.empty)) shouldBe ("FALSE", Seq.empty)
      PgMetadataFilterSql(Not(All)) shouldBe ("NOT (TRUE)", Seq.empty)
    }

    "bind one parameter per In value, after the key" in {
      val (sql, params) = PgMetadataFilterSql(In("lang", Set("en", "fr")))
      sql shouldBe "COALESCE(metadata->>? IN (?,?), FALSE)"
      params.head shouldBe "lang"
      params.tail.toSet shouldBe Set("en", "fr")
    }

    "combine And and Or, keeping parameter order" in {
      PgMetadataFilterSql(Or(And(All, HasKey("a")), Equals("b", "c"))) shouldBe
        ("((TRUE AND jsonb_exists(metadata, ?)) OR COALESCE(metadata->>? = ?, FALSE))", Seq("a", "b", "c"))
    }

    "cast a value to a number only where it is one, so text that is not a number never fails the query" in {
      val (sql, params) = PgMetadataFilterSql(Gte("rank", 9))
      sql shouldBe
        "COALESCE(CASE WHEN length(metadata->>?) <= 300 AND metadata->>? ~ '^-{0,1}([0-9]+[.]{0,1}[0-9]*|[.][0-9]+)$' " +
        "THEN CAST(metadata->>? AS double precision) >= CAST(? AS double precision) END, FALSE)"
      params shouldBe Seq("rank", "rank", "rank", "9.0")
      sql.count(_ == '?') shouldBe params.size
    }

    "use the operator of each range filter, and keep Not two-valued" in {
      Seq[(MetadataFilter, String)](Gt("n", 1) -> ">", Gte("n", 1) -> ">=", Lt("n", 1) -> "<", Lte("n", 1) -> "<=")
        .foreach { case (filter, op) =>
          PgMetadataFilterSql(filter)._1 should include(s"AS double precision) $op CAST(")
        }
      PgMetadataFilterSql(Not(Gt("n", 1)))._1 should startWith("NOT (COALESCE(CASE WHEN")
    }

    "match nothing for a range bound that is NaN or infinite" in {
      Seq(Double.NaN, Double.PositiveInfinity, Double.NegativeInfinity).foreach { bound =>
        PgMetadataFilterSql(Lt("n", bound)) shouldBe ("FALSE", Seq.empty)
      }
    }

    "read a time only where the server says the cast will work, so no text fails the query" in {
      val (sql, params) = PgMetadataFilterSql(CompareTime("at", Comparison.Gte, Instant.ofEpochMilli(1767225600000L)))
      sql shouldBe
        "COALESCE(CASE " +
        "WHEN metadata->>? ~ '^-{0,1}[0-9]+$' THEN " +
        "CASE WHEN pg_input_is_valid(metadata->>?, 'bigint') THEN CAST(metadata->>? AS bigint) END " +
        "WHEN metadata->>? ~ '^[0-9]{4}-[0-9]{2}-[0-9]{2}T([01][0-9]|2[0-3]):[0-5][0-9]:[0-5][0-9]" +
        "([.][0-9]{1,9}){0,1}(Z|[+]00:00)$' THEN " +
        "CASE WHEN pg_input_is_valid(substr(metadata->>?, 1, 19), 'timestamp') THEN " +
        "CAST(extract(epoch FROM CAST(substr(metadata->>?, 1, 19) AS timestamp)) AS bigint) * 1000 + " +
        "CAST(rpad(COALESCE(substring(metadata->>? FROM '[.]([0-9]{1,3})'), '0'), 3, '0') AS bigint) END " +
        "END >= CAST(? AS bigint), FALSE)"
      params shouldBe Seq.fill(7)("at") :+ "1767225600000"
      sql.count(_ == '?') shouldBe params.size
      (sql should not).include("\\")
    }

    "use the operator of each time filter, and keep Not two-valued" in {
      Comparison.values.toSeq.map(op => op -> PgMetadataFilterSql(CompareTime("t", op, Instant.EPOCH))._1).foreach {
        case (op, sql) => sql should include(s"END ${op.sql} CAST(? AS bigint)")
      }
      PgMetadataFilterSql(Not(MetadataFilter.after("t", Instant.EPOCH)))._1 should startWith("NOT (COALESCE(CASE WHEN")
    }

    "keep a time bound beyond every Long of milliseconds beyond every value" in {
      def bound(op: Comparison, value: Instant): (String, String) = {
        val (sql, params) = PgMetadataFilterSql(CompareTime("t", op, value))
        (sql.substring(sql.lastIndexOf("END ") + 4, sql.lastIndexOf(" CAST(?")), params.last)
      }
      val (min, max) = (Long.MinValue.toString, Long.MaxValue.toString)
      Seq(Comparison.Gt, Comparison.Gte).foreach { op =>
        bound(op, Instant.MAX) shouldBe (">", max)
        bound(op, Instant.MIN) shouldBe (">=", min)
      }
      Seq(Comparison.Lt, Comparison.Lte).foreach { op =>
        bound(op, Instant.MAX) shouldBe ("<=", max)
        bound(op, Instant.MIN) shouldBe ("<", min)
      }
      bound(Comparison.Gte, Instant.ofEpochMilli(Long.MaxValue).plusNanos(1)) shouldBe (">=", max)
    }

    "cast an integer only where it is known to fit, on any server version" in {
      val (sql, params) = PgMetadataFilterSql(CompareInteger("n", Comparison.Gte, Long.MinValue))
      sql shouldBe
        "COALESCE(CASE WHEN metadata->>? ~ '^-{0,1}0*[0-9]{1,19}$' THEN " +
        "CASE WHEN CAST(metadata->>? AS numeric) BETWEEN -9223372036854775808 AND 9223372036854775807 " +
        "THEN CAST(metadata->>? AS bigint) >= CAST(? AS bigint) END END, FALSE)"
      params shouldBe Seq("n", "n", "n", "-9223372036854775808")
      sql.count(_ == '?') shouldBe params.size
      Seq("\\", "pg_input_is_valid", "double precision").foreach(text => (sql should not).include(text))
      Comparison.values.foreach { op =>
        PgMetadataFilterSql(CompareInteger("n", op, 1))._1 should include(s" ${op.sql} CAST(? AS bigint)")
      }
      PgMetadataFilterSql(Not(CompareInteger("n", Comparison.Gt, 1)))._1 should startWith("NOT (COALESCE(CASE WHEN")
    }

    "read a list only after checking its length, counting its brackets and asking the server whether it is JSON" in {
      val list = "COALESCE(CASE WHEN length(metadata->>?) <= 10000000 THEN " +
        "CASE WHEN length(metadata->>?) - length(translate(metadata->>?, '[{', '')) <= 500 THEN " +
        "CASE WHEN pg_input_is_valid(metadata->>?, 'jsonb') THEN " +
        "CASE WHEN jsonb_typeof(CAST(metadata->>? AS jsonb)) = 'array' THEN "
      val (anySql, anyParams) = PgMetadataFilterSql(ContainsAny("t", Set("a", "b")))
      anySql shouldBe s"${list}jsonb_exists_any(CAST(metadata->>? AS jsonb), CAST(ARRAY[?,?] AS text[])) END END END END, FALSE)"
      anyParams shouldBe Seq.fill(6)("t") ++ Seq("a", "b")

      val (allSql, allParams) = PgMetadataFilterSql(ContainsAll("t", Set("a")))
      allSql shouldBe s"${list}jsonb_exists_all(CAST(metadata->>? AS jsonb), CAST(ARRAY[?] AS text[])) END END END END, FALSE)"
      allParams shouldBe Seq.fill(6)("t") :+ "a"
    }

    "need no element for an empty set: any of none is nothing, all of none is every list" in {
      PgMetadataFilterSql(ContainsAny("t", Set.empty)) shouldBe (("FALSE", Seq.empty))
      val (sql, params) = PgMetadataFilterSql(ContainsAll("t", Set.empty))
      sql should endWith("= 'array' THEN TRUE END END END END, FALSE)")
      params shouldBe Seq.fill(5)("t")
    }

    "bind exactly as many parameters as the SQL has placeholders" in {
      val filter =
        And(
          Not(In("x", Set("1", "2", "3"))),
          Or(
            Contains("y", "?"),
            Or(
              Not(HasKey("z")),
              Or(
                MetadataFilter.between("w", 1, 2),
                And(
                  MetadataFilter.after("v", Instant.EPOCH),
                  Or(
                    CompareInteger("u", Comparison.Lt, 3),
                    And(ContainsAny("t", Set("?", "b")), ContainsAll("s", Set("c")))
                  )
                )
              )
            )
          )
        )
      val (sql, params) = PgMetadataFilterSql(filter)
      sql.count(_ == '?') shouldBe params.size
    }
  }
}
