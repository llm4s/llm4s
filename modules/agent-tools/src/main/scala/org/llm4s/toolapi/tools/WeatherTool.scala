package org.llm4s.toolapi.tools

import org.llm4s.toolapi._
import org.llm4s.types.Result
import upickle.default._

import java.util.Locale

/**
 * A demonstration weather tool for examples and tests: it calls no weather service and returns fixed values for
 * any location (22.5 degrees Celsius or 72.5 Fahrenheit, "sunny"), and its description tells the model so (#3065).
 */
object WeatherTool {

  /** The tool's description: what it does, and that its answer is a fixed example, not a forecast. */
  val Description: String =
    "Retrieves current weather for the given location. A demonstration tool: it returns fixed example values " +
      "for any location, not real weather."

  // Define result type
  case class WeatherResult(
    location: String,
    temperature: Double,
    units: String,
    conditions: String
  )

  // Provide implicit reader/writer
  implicit val weatherResultRW: ReadWriter[WeatherResult] = macroRW

  /** The units the tool answers in, as its schema advertises them. */
  private val SupportedUnits: Seq[String] = Seq("celsius", "fahrenheit")

  // Define weather parameter schema
  val weatherParamsSchema: ObjectSchema[Map[String, Any]] = Schema
    .`object`[Map[String, Any]]("Weather request parameters")
    .withProperty(
      Schema.property(
        "location",
        Schema
          .string("City and country e.g. Bogotá, Colombia")
      )
    )
    .withProperty(
      Schema.property(
        "units",
        Schema
          .string("Units the temperature will be returned in.")
          .withEnum(SupportedUnits)
      )
    )

  // Define type-safe handler function
  def weatherHandler(params: SafeParameterExtractor): Either[ToolHandlerError, WeatherResult] =
    for {
      location <- params.getString("location")
      rawUnits <- params.getString("units")
      units    <- parseUnits(rawUnits).left.map(ToolHandlerError.failed)
    } yield {
      // In a real implementation, this would call an actual weather service
      val temp = if (units == "celsius") 22.5 else 72.5
      WeatherResult(
        location = location,
        temperature = temp,
        units = units,
        conditions = "sunny"
      )
    }

  /**
   * The canonical name of the units `value` names, trimmed and without regard to case (`" Celsius "` is
   * `celsius`), or an error naming the value sent and the supported units (#4070).
   */
  private def parseUnits(value: String): Either[String, String] = {
    val normalized = value.trim.toLowerCase(Locale.ROOT)
    SupportedUnits
      .find(_ == normalized)
      .toRight(s"Unsupported units '$value': supported units are ${SupportedUnits.map(u => s"'$u'").mkString(", ")}")
  }

  /**
   * The weather tool instance, returning a Result for safe error handling.
   */
  val toolSafe: Result[ToolFunction[WeatherResult]] = ToolBuilder[WeatherResult](
    "get_weather",
    WeatherTool.Description,
    weatherParamsSchema
  ).withHandler(weatherHandler).build()

}
