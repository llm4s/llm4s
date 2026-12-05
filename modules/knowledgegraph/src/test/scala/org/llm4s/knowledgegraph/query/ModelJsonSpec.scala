package org.llm4s.knowledgegraph.query

import org.llm4s.error.ProcessingError
import org.llm4s.types.Result
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

/**
 * `ModelJson` reads fields out of a model's JSON reply. Every accessor returns a `Result`, so these
 * tests pin which inputs give a value, which give `None`, and which give a `Left`.
 */
class ModelJsonSpec extends AnyFunSuite with Matchers {

  private val Ctx = "test context"

  private def field(value: ujson.Value): ujson.Obj = ujson.Obj("k" -> value)

  private def failed[A](result: Result[A]): ProcessingError = result match {
    case Left(e: ProcessingError) => e
    case other                    => fail(s"expected a ProcessingError, got $other")
  }

  // optString

  test("optString renders a whole number as its integer text") {
    ModelJson.optString(field(ujson.Num(42)), "k", Ctx) shouldBe Right(Some("42"))
  }

  test("optString keeps a whole number beyond Long range exact") {
    ModelJson.optString(ujson.read("""{"k": 1e20}"""), "k", Ctx) shouldBe Right(Some("100000000000000000000"))
  }

  test("optString renders a fractional number as is") {
    ModelJson.optString(field(ujson.Num(1.5)), "k", Ctx) shouldBe Right(Some("1.5"))
  }

  test("optString is None for an empty string, null or a missing key") {
    ModelJson.optString(field(ujson.Str("")), "k", Ctx) shouldBe Right(None)
    ModelJson.optString(field(ujson.Null), "k", Ctx) shouldBe Right(None)
    ModelJson.optString(ujson.Obj(), "k", Ctx) shouldBe Right(None)
  }

  test("optString refuses a boolean or an array") {
    failed(ModelJson.optString(field(ujson.True), "k", Ctx))
    failed(ModelJson.optString(field(ujson.Arr(1, 2)), "k", Ctx))
  }

  // string

  test("string requires the key when it is missing or empty") {
    failed(ModelJson.string(ujson.Obj(), "k", Ctx)).message should include("requires 'k'")
    failed(ModelJson.string(field(ujson.Str("")), "k", Ctx)).message should include("requires 'k'")
  }

  // optInt

  test("optInt accepts a whole number and a numeric string") {
    ModelJson.optInt(field(ujson.Num(2)), "k", Ctx) shouldBe Right(Some(2))
    ModelJson.optInt(field(ujson.Str("2")), "k", Ctx) shouldBe Right(Some(2))
    ModelJson.optInt(field(ujson.Str(" 7 ")), "k", Ctx) shouldBe Right(Some(7))
  }

  test("optInt accepts both ends of the Int range") {
    ModelJson.optInt(field(ujson.Num(Int.MinValue.toDouble)), "k", Ctx) shouldBe Right(Some(Int.MinValue))
    ModelJson.optInt(field(ujson.Num(Int.MaxValue.toDouble)), "k", Ctx) shouldBe Right(Some(Int.MaxValue))
  }

  test("optInt refuses a fraction, a non-numeric string and a number out of Int range") {
    failed(ModelJson.optInt(field(ujson.Num(2.5)), "k", Ctx))
    failed(ModelJson.optInt(field(ujson.Str("x")), "k", Ctx))
    failed(ModelJson.optInt(field(ujson.Num(3000000000d)), "k", Ctx))
  }

  // optBool

  test("optBool accepts booleans and their text in any case") {
    ModelJson.optBool(field(ujson.True), "k", Ctx) shouldBe Right(Some(true))
    ModelJson.optBool(field(ujson.Str("TRUE")), "k", Ctx) shouldBe Right(Some(true))
    ModelJson.optBool(field(ujson.Str("false")), "k", Ctx) shouldBe Right(Some(false))
  }

  test("optBool refuses other strings and numbers") {
    failed(ModelJson.optBool(field(ujson.Str("yes")), "k", Ctx))
    failed(ModelJson.optBool(field(ujson.Num(1)), "k", Ctx))
  }

  // first / obj

  test("obj reads an object out of a code fence") {
    val reply = "```json\n{\"a\": 1}\n```"
    ModelJson.obj(reply, Ctx).map(_("a").num) shouldBe Right(1d)
  }

  test("obj reads an object out of prose") {
    val reply = """Here you go: {"a":1} hope it helps"""
    ModelJson.obj(reply, Ctx).map(_("a").num) shouldBe Right(1d)
  }

  test("first refuses a reply with no JSON and names the context") {
    failed(ModelJson.first("no json here", '{', Ctx)).message should include(Ctx)
  }
}
