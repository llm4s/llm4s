package org.llm4s.vectorstore.skunk

import cats.effect.{ IO, Resource }
import cats.effect.unsafe.implicits.global
import org.llm4s.error.ProcessingError
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import _root_.skunk.{ RedactionStrategy, Session }
import _root_.skunk.codec.all.text
import _root_.skunk.implicits.*
import _root_.skunk.exception.{ PostgresErrorException, SkunkException }
import _root_.skunk.util.Origin

class SkunkErrorSpec extends AnyFunSuite with Matchers {

  private def createError(exception: Throwable): ProcessingError = {
    val pool = Resource.eval(IO.raiseError[Session[IO]](exception))
    SkunkVectorStore.create(pool, "vectors").unsafeRunSync() match {
      case Left(error: ProcessingError) => error
      case other                        => fail(s"Expected a processing error, got $other")
    }
  }

  test("create reports only SQLSTATE for a PostgreSQL error") {
    val exception = new PostgresErrorException(
      "SELECT private_content",
      None,
      Map('S' -> "ERROR", 'C' -> "42501", 'M' -> "private_server_message", 'D' -> "private_detail"),
      Nil
    )
    val error = createError(exception)
    error.message shouldBe "Processing failed during skunk-vector-store: Failed to create the table: SQLSTATE 42501"
    error.cause shouldBe None
  }

  test("create reports the short Skunk message without SQL, source paths or bound arguments") {
    val exception = SkunkException.fromQueryAndArguments(
      message = "Unexpected row count",
      query = sql"SELECT $text AS private_content".query(text),
      args = "private_argument",
      callSite = None,
      hint = Some("private_detail"),
      argsOrigin = Some(Origin("/synthetic/private/Source.scala", 10)),
      redactionStrategy = RedactionStrategy.None
    )
    exception.getMessage should include("private_argument")
    exception.getMessage should include("/synthetic/private/Source.scala")
    val error = createError(exception)
    error.message shouldBe "Processing failed during skunk-vector-store: Failed to create the table: Unexpected row count"
    error.cause shouldBe None
  }
}
