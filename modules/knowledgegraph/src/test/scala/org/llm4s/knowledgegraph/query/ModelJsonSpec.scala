package org.llm4s.knowledgegraph.query

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

/**
 * `ModelJson` reads fields out of a model's JSON reply for the query paths. These tests pin the
 * whole accessor contract: the tolerant forms (numeric node ids, numeric strings, case-insensitive
 * booleans), every `Left`, and how `first` digs the JSON out of a fenced or prose reply.
 *
 * Messages are asserted by a stable fragment only (the field or the context they name), never by
 * their full wording.
 */
class ModelJsonSpec extends AnyFunSuite with Matchers {

  private val context                         = "test_query"
  private def json(text: String): ujson.Value = ujson.read(text)

  test("optString reads a number as its exact text, including above Long.MaxValue") {
    ModelJson.optString(json("""{"id": 42}"""), "id", context) shouldBe Right(Some("42"))
    ModelJson.optString(json("""{"id": 1.5}"""), "id", context) shouldBe Right(Some("1.5"))
    // Double.toLong saturates at Long.MaxValue, which would read back as a different, valid-looking id.
    ModelJson.optString(json("""{"id": 1e20}"""), "id", context) shouldBe Right(Some("100000000000000000000"))
    ModelJson.optString(json("""{"id": -1e20}"""), "id", context) shouldBe Right(Some("-100000000000000000000"))
  }

  test("optString of an empty string, null or a missing key is None") {
    ModelJson.optString(json("""{"id": ""}"""), "id", context) shouldBe Right(None)
    ModelJson.optString(json("""{"id": null}"""), "id", context) shouldBe Right(None)
    ModelJson.optString(json("{}"), "id", context) shouldBe Right(None)
  }

  test("optString of a value that is neither text nor a number is a Left") {
    ModelJson.optString(json("""{"id": true}"""), "id", context).isLeft shouldBe true
    ModelJson.optString(json("""{"id": [1]}"""), "id", context).isLeft shouldBe true
  }

  test("string requires the key, saying so") {
    ModelJson.string(json("""{}"""), "id", context).left.toOption.get.message should include("requires 'id'")
    ModelJson.string(json("""{"id": ""}"""), "id", context).left.toOption.get.message should include("requires 'id'")
  }

  test("optInt accepts 2, \"2\" and \" 7 \", and Int.MinValue") {
    ModelJson.optInt(json("""{"k": 2}"""), "k", context) shouldBe Right(Some(2))
    ModelJson.optInt(json("""{"k": "2"}"""), "k", context) shouldBe Right(Some(2))
    ModelJson.optInt(json("""{"k": " 7 "}"""), "k", context) shouldBe Right(Some(7))
    // Its absolute value overflows Int.MaxValue, but it fits an Int.
    ModelJson.optInt(json("""{"k": -2147483648}"""), "k", context) shouldBe Right(Some(Int.MinValue))
    ModelJson.optInt(json("""{"k": null}"""), "k", context) shouldBe Right(None)
    ModelJson.optInt(json("{}"), "k", context) shouldBe Right(None)
  }

  test("optInt rejects 2.5, \"x\" and 3000000000") {
    ModelJson.optInt(json("""{"k": 2.5}"""), "k", context).isLeft shouldBe true
    ModelJson.optInt(json("""{"k": "x"}"""), "k", context).isLeft shouldBe true
    ModelJson.optInt(json("""{"k": 3000000000}"""), "k", context).isLeft shouldBe true
  }

  test("optBool accepts true, \"TRUE\" and \"false\"; rejects \"yes\" and 1") {
    ModelJson.optBool(json("""{"k": true}"""), "k", context) shouldBe Right(Some(true))
    ModelJson.optBool(json("""{"k": "TRUE"}"""), "k", context) shouldBe Right(Some(true))
    ModelJson.optBool(json("""{"k": "false"}"""), "k", context) shouldBe Right(Some(false))
    ModelJson.optBool(json("""{"k": null}"""), "k", context) shouldBe Right(None)
    ModelJson.optBool(json("""{"k": "yes"}"""), "k", context).isLeft shouldBe true
    ModelJson.optBool(json("""{"k": 1}"""), "k", context).isLeft shouldBe true
  }

  test("first reads an object out of a code fence and out of prose") {
    val fenced = ModelJson.obj("```json\n{\"a\": 1}\n```", context)
    fenced shouldBe a[Right[_, _]]
    fenced.toOption.get("a").num shouldBe 1

    val prose = ModelJson.obj("Here you go: {\"a\": 1} hope it helps", context)
    prose shouldBe a[Right[_, _]]
    prose.toOption.get("a").num shouldBe 1
  }

  test("first refuses a reply with no JSON, naming the context") {
    val refused = ModelJson.first("no json here", '{', context)
    refused.isLeft shouldBe true
    refused.left.toOption.get.message should include(context)
  }
}
