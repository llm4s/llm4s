package org.llm4s.toolapi.tools

import org.llm4s.toolapi.{ ToolCallError, ToolFunction }
import org.llm4s.toolapi.tools.WeatherTool.WeatherResult
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * Tests for [[WeatherTool]], run through `toolSafe` and `execute`. The tool calls no weather service, so every
 * expected value is one of its fixed demo answers: 22.5 for `celsius`, 72.5 for `fahrenheit`.
 */
class WeatherToolSpec extends AnyFlatSpec with Matchers {

  // A def, not a val: `fail` during construction would trip the compiler's strict-initialisation check.
  private def tool: ToolFunction[WeatherResult] =
    WeatherTool.toolSafe.fold(e => fail(s"Tool creation failed: ${e.formatted}"), identity)

  private def run(args: (String, ujson.Value)*): Either[ToolCallError, ujson.Value] =
    tool.execute(ujson.Obj.from(args))

  private def ok(args: (String, ujson.Value)*): ujson.Value =
    run(args: _*).fold(e => fail(s"Expected Right but got Left: ${e.message}"), identity)

  private def failure(args: (String, ujson.Value)*): ToolCallError =
    run(args: _*).fold(identity, r => fail(s"Expected Left but got Right: $r"))

  "WeatherTool" should "answer 22.5 in celsius and 72.5 in fahrenheit" in {
    val celsius = ok("location" -> "Oslo, Norway", "units" -> "celsius")
    celsius("temperature").num shouldBe 22.5
    celsius("units").str shouldBe "celsius"
    celsius("conditions").str shouldBe "sunny"

    val fahrenheit = ok("location" -> "Oslo, Norway", "units" -> "fahrenheit")
    fahrenheit("temperature").num shouldBe 72.5
    fahrenheit("units").str shouldBe "fahrenheit"
  }

  it should "echo the location back as sent" in {
    ok("location" -> "Bogotá, Colombia", "units" -> "celsius")("location").str shouldBe "Bogotá, Colombia"
  }

  it should "read units in any case and with surrounding spaces, returning the canonical name (#4070)" in {
    Seq("Celsius" -> 22.5, " celsius " -> 22.5, "CELSIUS" -> 22.5, "FAHRENHEIT" -> 72.5, "Fahrenheit\t" -> 72.5)
      .foreach { case (sent, expected) =>
        val reply = ok("location" -> "Oslo, Norway", "units" -> sent)
        withClue(s"units '$sent': ") {
          reply("temperature").num shouldBe expected
          reply("units").str shouldBe (if (expected == 22.5) "celsius" else "fahrenheit")
        }
      }
  }

  it should "refuse any other units, naming the value sent and the supported units (#4070)" in {
    Seq("kelvin", "", "  ", "c").foreach { sent =>
      failure("location" -> "Oslo, Norway", "units" -> sent) match {
        case ToolCallError.HandlerError(name, message) =>
          withClue(s"units '$sent': ") {
            name shouldBe "get_weather"
            message should include(s"'$sent'")
            message should include("'celsius'")
            message should include("'fahrenheit'")
          }
        case other => fail(s"Expected a HandlerError for '$sent' but got $other")
      }
    }
  }

  it should "report a missing or wrongly typed location or units by name" in {
    failure("units" -> "celsius").message should include("location")
    failure("location" -> "Oslo, Norway").message should include("units")
    failure("location" -> "Oslo, Norway", "units" -> 5).message should include("units")
    failure("location" -> 5, "units" -> "celsius").message should include("location")
  }
}
