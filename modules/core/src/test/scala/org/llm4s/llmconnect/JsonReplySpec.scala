package org.llm4s.llmconnect

import org.llm4s.error.ValidationError
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * [[JsonReply]], the public way to read the JSON in a model's reply (#2952): it finds what `completeStructured` and
 * an agent's output parsing find (`ExtractJsonSpec` pins the extraction itself), and reports a reply with no JSON as
 * an agent does.
 */
class JsonReplySpec extends AnyFlatSpec with Matchers {

  "JsonReply.extract" should "find the JSON a model wrapped in a fence or in prose" in {
    JsonReply.extract("```json\n{\"a\":1}\n```") shouldBe """{"a":1}"""
    JsonReply.extract("""Sure {not json} here it is: {"a":1} hope that helps""") shouldBe """{"a":1}"""
    JsonReply.extract("""The list: [1, 2] done""") shouldBe "[1, 2]"
  }

  it should "be what LLMClient's own extraction returns, on every kind of reply" in {
    Seq("{}", "  [1]  ", "prose {\"a\":[1,{\"b\":2}]} more", "```\n[]\n```", "no json at all", "")
      .foreach(reply => JsonReply.extract(reply) shouldBe LLMClient.extractJson(reply))
  }

  "JsonReply.parse" should "return the value in the reply" in {
    JsonReply.parse("Answer: {\"city\":\"Oslo\"}") shouldBe Right(ujson.Obj("city" -> "Oslo"))
  }

  it should "report a reply with no JSON, or JSON null, as an agent's output check does" in {
    val noJson = JsonReply.parse("I cannot answer that")
    noJson.isLeft shouldBe true
    val error = noJson.left.toOption.collect { case v: ValidationError => v }.getOrElse(fail("not a ValidationError"))
    error.field shouldBe "output"
    error.violations.head should startWith("$: the answer is not JSON:")
    JsonReply.parse("null").left.toOption.collect { case v: ValidationError => v.violations } shouldBe
      Some(Seq("$: the answer is JSON null"))
  }

  "JsonReply.extractObject" should "pass over an array in the prose before the object" in {
    val obj = """{"city":"Oslo"}"""
    JsonReply.extractObject(s"According to source [1], the city is: $obj") shouldBe obj
    JsonReply.extractObject(s"See [1][2]:\n```json\n$obj\n```\nas [3] says") shouldBe obj
    JsonReply.extractObject((1 to 40).map(i => s"claim [$i]").mkString("", ", ", s": $obj")) shouldBe obj
  }

  it should "never take an object out of an array" in {
    val cities = """[{"city":"Oslo"},{"city":"Rome"}]"""
    JsonReply.extractObject(s"The cities: $cities") shouldBe cities
    JsonReply.extractObject(s"""Not $cities but {"city":"Paris"}""") shouldBe """{"city":"Paris"}"""
  }

  it should "otherwise return what extract returns" in
    Seq("{}", "[1]", "Sure {not json} {\"a\":[1]} more", "```\n{\"a\":1}\n```", "only [1] here", "no json", "")
      .foreach(reply => JsonReply.extractObject(reply) shouldBe JsonReply.extract(reply))

  "JsonReply.extractArray" should "preserve an unclosed array of objects instead of taking its nested array" in {
    val nested    = """[{"city":"Oslo"}]"""
    val truncated = s"""The cities: [{"districts":$nested}"""
    JsonReply.extractArray(truncated) shouldBe truncated
    JsonReply.extractArray(truncated + "]") shouldBe s"""[{"districts":$nested}]"""
    JsonReply.extractOf(truncated, '[') shouldBe nested
  }

  "JsonReply.extractOf" should "take only the kind asked for, skipping the other kind in the prose" in {
    JsonReply.extractOf("""Note {"a":1}. Scores: [0.5, 0.7]""", '[') shouldBe "[0.5, 0.7]"
    JsonReply.extractOf("""[1] then {"question":"q","answer":"a"}""", '{') shouldBe """{"question":"q","answer":"a"}"""
    JsonReply.extractOf("```json\n[1,2]\n```", '[') shouldBe "[1,2]"
    JsonReply.extractOf("nothing", '[') shouldBe "nothing"
    // a reply that is JSON is read as it is: an object nested in the array it is, is not taken for the reply
    JsonReply.extractOf("""[{"a":1},{"a":2}]""", '{') shouldBe """[{"a":1},{"a":2}]"""
  }
}
