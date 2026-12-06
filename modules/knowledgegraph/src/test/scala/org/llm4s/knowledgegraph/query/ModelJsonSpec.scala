package org.llm4s.knowledgegraph.query

import org.llm4s.error.ProcessingError
import org.llm4s.types.Result
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

/**
 * `ModelJson` reads fields out of a model's JSON reply for the graph query pipeline. These tests pin its contract:
 * which values each accessor accepts, what it reads them as, and that every other shape is a `Left`, never an
 * exception. Messages are asserted by a stable fragment only.
 */
class ModelJsonSpec extends AnyFunSuite with Matchers {

  private val Context = "test context"

  private def field(value: ujson.Value): ujson.Value = ujson.Obj("k" -> value)

  private def processingError[A](result: Result[A]): ProcessingError =
    result match {
      case Left(e: ProcessingError) => e
      case other                    => fail(s"Expected Left(ProcessingError), got: $other")
    }

  // ---- optString ----

  test("optString reads a whole number as its integer text") {
    ModelJson.optString(field(ujson.Num(42)), "k", Context) shouldBe Right(Some("42"))
    ModelJson.optString(field(ujson.Num(-7)), "k", Context) shouldBe Right(Some("-7"))
  }

  test("optString reads a whole number beyond Long range as its real value, not Long.MaxValue") {
    ModelJson.optString(field(ujson.Num(1e20)), "k", Context) shouldBe Right(Some("100000000000000000000"))
    ModelJson.optString(field(ujson.Num(-1e20)), "k", Context) shouldBe Right(Some("-100000000000000000000"))
    ModelJson.optString(ujson.read("""{"k": 1e20}"""), "k", Context) shouldBe Right(Some("100000000000000000000"))
  }

  test("optString reads a fractional number as its decimal text") {
    ModelJson.optString(field(ujson.Num(1.5)), "k", Context) shouldBe Right(Some("1.5"))
  }

  test("optString reads a non-empty string as itself") {
    ModelJson.optString(field(ujson.Str("node-1")), "k", Context) shouldBe Right(Some("node-1"))
  }

  test("optString reads an empty string, null or a missing key as None") {
    ModelJson.optString(field(ujson.Str("")), "k", Context) shouldBe Right(None)
    ModelJson.optString(field(ujson.Null), "k", Context) shouldBe Right(None)
    ModelJson.optString(ujson.Obj(), "k", Context) shouldBe Right(None)
  }

  test("optString refuses a boolean or an array") {
    processingError(ModelJson.optString(field(ujson.True), "k", Context)).message should include("'k'")
    processingError(ModelJson.optString(field(ujson.Arr(1)), "k", Context)).message should include("'k'")
  }

  // ---- string ----

  test("string requires the key") {
    processingError(ModelJson.string(ujson.Obj(), "k", Context)).message should include("requires 'k'")
    processingError(ModelJson.string(field(ujson.Str("")), "k", Context)).message should include("requires 'k'")
    ModelJson.string(field(ujson.Num(42)), "k", Context) shouldBe Right("42")
  }

  // ---- optInt ----

  test("optInt reads a whole number or a numeric string") {
    ModelJson.optInt(field(ujson.Num(2)), "k", Context) shouldBe Right(Some(2))
    ModelJson.optInt(field(ujson.Str("2")), "k", Context) shouldBe Right(Some(2))
    ModelJson.optInt(field(ujson.Str(" 7 ")), "k", Context) shouldBe Right(Some(7))
    ModelJson.optInt(field(ujson.Null), "k", Context) shouldBe Right(None)
    ModelJson.optInt(ujson.Obj(), "k", Context) shouldBe Right(None)
  }

  test("optInt accepts both ends of the Int range, Int.MinValue included") {
    ModelJson.optInt(field(ujson.Num(Int.MinValue.toDouble)), "k", Context) shouldBe Right(Some(Int.MinValue))
    ModelJson.optInt(field(ujson.Num(Int.MaxValue.toDouble)), "k", Context) shouldBe Right(Some(Int.MaxValue))
  }

  test("optInt refuses a fraction, a non-numeric string and a number outside the Int range") {
    processingError(ModelJson.optInt(field(ujson.Num(2.5)), "k", Context)).message should include("whole number")
    processingError(ModelJson.optInt(field(ujson.Str("x")), "k", Context)).message should include("whole number")
    processingError(ModelJson.optInt(field(ujson.Num(3000000000d)), "k", Context)).message should include(
      "whole number"
    )
    processingError(ModelJson.optInt(field(ujson.Num(Int.MinValue.toDouble - 1)), "k", Context)).message should include(
      "whole number"
    )
  }

  // ---- optBool ----

  test("optBool reads a boolean or a true/false string in any case") {
    ModelJson.optBool(field(ujson.True), "k", Context) shouldBe Right(Some(true))
    ModelJson.optBool(field(ujson.Str("TRUE")), "k", Context) shouldBe Right(Some(true))
    ModelJson.optBool(field(ujson.Str("false")), "k", Context) shouldBe Right(Some(false))
    ModelJson.optBool(ujson.Obj(), "k", Context) shouldBe Right(None)
  }

  test("optBool refuses other strings and numbers") {
    processingError(ModelJson.optBool(field(ujson.Str("yes")), "k", Context)).message should include("boolean")
    processingError(ModelJson.optBool(field(ujson.Num(1)), "k", Context)).message should include("boolean")
  }

  // ---- first / obj ----

  test("obj reads an object out of a code fence") {
    val reply = "```json\n{\"a\": 1}\n```"
    ModelJson.obj(reply, Context).map(_("a").num) shouldBe Right(1d)
  }

  test("obj reads an object out of prose") {
    ModelJson.obj("""Here you go: {"a":1} hope it helps""", Context).map(_("a").num) shouldBe Right(1d)
  }

  test("first reads an array out of prose") {
    ModelJson.first("""The ids are [1, 2] as asked""", '[', Context).map(_.arr.length) shouldBe Right(2)
  }

  test("obj and first refuse a reply with no JSON, naming the context") {
    processingError(ModelJson.obj("no json here", Context)).message should include(Context)
    processingError(ModelJson.first("no json here", '[', Context)).message should include(Context)
  }
}
