package org.llm4s.vectorstore

import org.llm4s.security.{ KnownSecrets, Secret }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.sql.{ BatchUpdateException, SQLException }

/** The messages below are the ones pgjdbc 42.7.11 gives for PostgreSQL 16 (#4367). */
class PgErrorsSpec extends AnyFlatSpec with Matchers {

  private def batch(server: SQLException): BatchUpdateException = {
    val e = new BatchUpdateException(
      "Batch entry 0 INSERT INTO docs (id, content) VALUES (('ID'), ('TEXT')) was aborted: " +
        s"${server.getMessage}  Call getNextException to see other errors in the batch.",
      server.getSQLState,
      0,
      Array.empty[Int],
      server
    )
    e.setNextException(server)
    e
  }

  "PgErrors" should "report the server's error of a failed batch, not its statement" in {
    val server = new SQLException("ERROR: NaN not allowed in vector", "22000")

    PgErrors.message(batch(server)) shouldBe "ERROR: NaN not allowed in vector"
    (PgErrors.withoutRow(batch(server)) should be).theSameInstanceAs(server)
  }

  it should "not report the statement of a failed batch that has no server error" in {
    val alone = new BatchUpdateException("Batch entry 0 INSERT INTO docs VALUES (('ID')) was aborted", "08006", 7, null)

    PgErrors.message(alone) shouldBe "the batch failed without an error from the server"
    PgErrors.withoutRow(alone) match {
      case sql: SQLException => (sql.getSQLState, sql.getErrorCode) shouldBe (("08006", 7))
      case other             => fail(s"expected a SQLException, got $other")
    }
  }

  it should "leave out the lines of a server error that quote the row" in {
    val json = new SQLException(
      "ERROR: unsupported Unicode escape sequence\n  Detail: \\u0000 cannot be converted to text.\n" +
        "  Where: JSON data, line 1: {\"owner\":\"META\\u0000...",
      "22P05",
      7
    )
    val notNull = new SQLException(
      "ERROR: null value in column \"content\" of relation \"docs\" violates not-null constraint\n" +
        "  Detail: Failing row contains (ID, null, {\"owner\": \"META\"}).",
      "23502"
    )

    Seq(json, batch(json)).foreach { e =>
      PgErrors.message(e) shouldBe "ERROR: unsupported Unicode escape sequence"
      PgErrors.withoutRow(e) match {
        case sql: SQLException =>
          sql.getMessage shouldBe "ERROR: unsupported Unicode escape sequence"
          sql.getSQLState shouldBe "22P05"
          sql.getErrorCode shouldBe 7
          sql.getStackTrace shouldBe json.getStackTrace
          Option(sql.getCause) shouldBe None
        case other => fail(s"expected a SQLException, got $other")
      }
    }
    PgErrors.message(batch(notNull)) shouldBe
      "ERROR: null value in column \"content\" of relation \"docs\" violates not-null constraint"
  }

  it should "keep an exception that is not from the database, and name one without a message" in {
    val refused = new IllegalStateException("Cannot ingest into non-leaf collection (id 7)\nsecond line")

    (PgErrors.withoutRow(refused) should be).theSameInstanceAs(refused)
    PgErrors.message(refused) shouldBe refused.getMessage
    PgErrors.message(new SQLException()) shouldBe "java.sql.SQLException"
  }

  it should "redact a registered credential" in KnownSecrets.isolated {
    Secret("pg-errors-password-0001")

    val message = PgErrors.message(new SQLException("FATAL: no access with pg-errors-password-0001", "28P01"))

    message should startWith("FATAL: no access with ")
    (message should not).include("pg-errors-password-0001")
  }
}
