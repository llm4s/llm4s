package org.llm4s.toolapi.builtin.core

import org.llm4s.toolapi.{ SafeParameterExtractor, ToolFunction }
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.{ Clock, Instant, OffsetDateTime, ZoneOffset }
import java.util.Locale

/** #3065: the core tools' small wrong results. */
class CoreToolResultsSpec extends AnyFlatSpec with Matchers with EitherValues {

  private def run[A](tool: org.llm4s.types.Result[ToolFunction[A]], params: (String, ujson.Value)*): Either[String, A] =
    tool.fold(e => fail(e.formatted), _.handler(SafeParameterExtractor(ujson.Obj.from(params))).left.map(_.message))

  private def json(params: (String, ujson.Value)*)      = run(JSONTool.toolSafe, params: _*)
  private def calculate(params: (String, ujson.Value)*) = run(CalculatorTool.toolSafe, params: _*)
  private val Instant1                                  = Instant.parse("2026-11-26T09:00:00.250Z")
  private def dateTime(params: (String, ujson.Value)*) =
    run(DateTimeTool.toolSafe(Clock.fixed(Instant1, ZoneOffset.UTC)), params: _*)

  private def withLocale[A](locale: Locale)(body: => A): A = {
    val previous = Locale.getDefault
    Locale.setDefault(locale)
    val result = scala.util.Try(body)
    Locale.setDefault(previous)
    result.get
  }

  "json_tool" should "format numbers exactly as they are written" in {
    val formatted = json("operation" -> "format", "json" -> """{"id": 9007199254740993, "x": 1.0, "e": 1E+2}""")
    formatted.value.formatted should include("9007199254740993")
    formatted.value.formatted should include("1.0")
    formatted.value.formatted should include("1E+2")
    json("operation" -> "parse", "json" -> "[1.50]").value.formatted should include("1.50")
  }

  it should "keep a queried number's digits" in {
    json(
      "operation" -> "query",
      "json"      -> """{"a": {"id": 9007199254740993}}""",
      "path"      -> "a.id"
    ).value.formatted shouldBe
      "9007199254740993"
  }

  it should "address a key holding dots or brackets with a quoted segment" in {
    val doc = """{"a.b": {"c[0]": "deep"}, "plain": ["x", "y"]}"""
    json("operation" -> "query", "json" -> doc, "path" -> """["a.b"]['c[0]']""").value.formatted shouldBe "deep"
    json("operation" -> "query", "json" -> doc, "path" -> """plain[1]""").value.formatted shouldBe "y"
    json("operation" -> "query", "json" -> """{"q\"k": 1}""", "path" -> """["q\"k"]""").value.formatted shouldBe "1"
  }

  it should "read a very long quoted key without overflowing the stack" in {
    val key = "k" * 100000
    val doc = ujson.write(ujson.Obj(key -> "found"))
    json("operation" -> "query", "json" -> doc, "path" -> s"""["$key"]""").value.formatted shouldBe "found"
    json("operation" -> "query", "json" -> doc, "path" -> s"""["$key""").isLeft shouldBe true
  }

  it should "read a leading $ as the document itself" in {
    val doc = """{"a": {"b": 2}, "$": 3}"""
    json("operation" -> "query", "json" -> doc, "path" -> "$.a.b").value.formatted shouldBe "2"
    json("operation" -> "query", "json" -> doc, "path" -> """["$"]""").value.formatted shouldBe "3"
  }

  it should "tell the model that formatted keeps exact numbers and result does not" in {
    val description = JSONTool.toolSafe.fold(e => fail(e.formatted), _.description)
    description should include("'formatted' keeps every number exactly as written")
    description should include("'result' holds numbers as 64-bit floats")
    json("operation" -> "parse", "json" -> """{"id": 9007199254740993}""").value.formatted should include(
      "9007199254740993"
    )
  }

  it should "read its operation whatever the default locale" in {
    withLocale(Locale.forLanguageTag("tr-TR")) {
      json("operation" -> "VALIDATE", "json" -> "{}").value.success shouldBe true
    }
  }

  "calculator" should "not show a small non-zero result as 0" in {
    calculate("operation" -> "divide", "a" -> 1, "b" -> 10000000).value.formatted shouldBe "0.0000001"
  }

  it should "write a whole result beyond Long exactly" in {
    calculate("operation" -> "power", "a" -> 2, "b" -> 63).value.formatted shouldBe "9223372036854775808"
    calculate("operation" -> "add", "a" -> 2, "b" -> 3).value.formatted shouldBe "5"
  }

  it should "keep the sign of a in modulo, and read DIVIDE under a Turkish locale" in {
    calculate("operation" -> "modulo", "a" -> -7, "b" -> 3).value.result shouldBe -1.0
    withLocale(Locale.forLanguageTag("tr-TR")) {
      calculate("operation" -> "DIVIDE", "a" -> 1, "b" -> 4).value.formatted shouldBe "0.25"
    }
  }

  "get_current_datetime" should "give an RFC 3339 time and epoch seconds beside the existing fields" in {
    val result = dateTime("timezone" -> "Europe/Berlin").value
    result.iso8601 shouldBe "2026-11-26T10:00:00.25+01:00[Europe/Berlin]"
    result.rfc3339 shouldBe "2026-11-26T10:00:00.25+01:00"
    OffsetDateTime.parse(result.rfc3339).toInstant shouldBe Instant1
    result.epochSeconds shouldBe Instant1.getEpochSecond
    result.timestamp shouldBe Instant1.toEpochMilli
  }

  it should "read a zone id in any case and with surrounding spaces" in {
    val result = dateTime("timezone" -> "  europe/berlin ").value
    result.timezone shouldBe "Europe/Berlin"
    result.rfc3339 should endWith("+01:00")
    dateTime("timezone" -> "utc").value.timezone shouldBe "UTC"
    dateTime("timezone" -> "Nowhere/Atlantis").isLeft shouldBe true
  }

  it should "read an offset after a UTC, GMT or UT prefix in any case" in {
    dateTime("timezone" -> "utc+1").value.rfc3339 shouldBe "2026-11-26T10:00:00.25+01:00"
    dateTime("timezone" -> " gmt-05:00 ").value.rfc3339 shouldBe "2026-11-26T04:00:00.25-05:00"
    dateTime("timezone" -> "Ut+02:00").value.rfc3339 shouldBe "2026-11-26T11:00:00.25+02:00"
    dateTime("timezone" -> "utc+99").isLeft shouldBe true
  }

  it should "give rfc3339 in UTC when the offset has seconds, which RFC 3339 cannot write" in {
    val result = dateTime("timezone" -> "+01:00:30").value
    result.rfc3339 shouldBe "2026-11-26T09:00:00.25Z"
    result.iso8601 should include("+01:00:30")
    OffsetDateTime.parse(result.rfc3339).toInstant shouldBe Instant1
  }
}
