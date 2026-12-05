package org.llm4s.jev

import org.llm4s.error.ValidationError
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class JevHeadersSpec extends AnyFlatSpec with Matchers with EitherValues {

  private def refused(result: Result[Unit]): ValidationError =
    result.left.value match {
      case v: ValidationError => v
      case other              => fail(s"expected a ValidationError, got $other")
    }

  "JevHeaders.validate" should "accept no headers, an ordinary header, an empty value and a value with a tab" in {
    JevHeaders.validate("headers", Map.empty) shouldBe Right(())
    JevHeaders.validate("headers", Map("X-Team" -> "platform")) shouldBe Right(())
    JevHeaders.validate("headers", Map("X-Empty" -> "")) shouldBe Right(())
    JevHeaders.validate("headers", Map("X-Tabbed" -> "a\tb")) shouldBe Right(())
  }

  it should "refuse every header the client sets itself, in any case" in {
    val spellings = JevHeaders.Reserved.toSeq ++ Seq("Authorization", "CONTENT-TYPE", "Host")

    spellings.foreach { name =>
      val error = refused(JevHeaders.validate("llm4s.jev.headers", Map(name -> "x")))
      error.field shouldBe "llm4s.jev.headers"
      error.message should include(s"the client sets the $name header itself")
    }
  }

  it should "refuse two names that differ only in case, naming both" in {
    val error = refused(JevHeaders.validate("headers", Map("x-a" -> "2", "X-A" -> "1")))

    error.field shouldBe "headers"
    error.message should include("X-A and x-a are the same header")
  }

  it should "refuse a name that is not a token" in {
    Seq("", "X Team", "X:Team", "X-Team\r\nX-Evil").foreach { name =>
      refused(JevHeaders.validate("headers", Map(name -> "v"))).message should include("must be a non-empty token")
    }
  }

  it should "refuse a value with a line break, a non-ASCII character or DEL" in {
    Seq("a\r\nX-Evil: 1", "a\nb", "café", "a\u007fb").foreach { value =>
      refused(JevHeaders.validate("headers", Map("X-Team" -> value))).message should
        include("the value of header X-Team must be printable ASCII")
    }
  }

  "JevHeaders.merge" should "let an override replace a base header whatever its case, and keep the rest" in {
    val base = Map("X-Team" -> "platform", "X-Trace" -> "abc")

    JevHeaders.merge(base, Map("x-team" -> "search", "X-New" -> "1")) shouldBe
      Map("x-team" -> "search", "X-Trace" -> "abc", "X-New" -> "1")
  }
}
