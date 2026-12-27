package org.llm4s.toolapi.builtin.core

import org.llm4s.toolapi._
import org.llm4s.types.Result
import upickle.default._

/**
 * Result from calculator operations.
 */
case class CalculatorResult(
  expression: String,
  result: Double,
  formatted: String
)

object CalculatorResult {
  implicit val calculatorResultRW: ReadWriter[CalculatorResult] = macroRW[CalculatorResult]
}

/**
 * Tool for performing mathematical calculations.
 *
 * Supports:
 * - Basic arithmetic: add, subtract, multiply, divide
 * - Power and square root
 * - Percentage calculations
 * - Absolute value, min, max
 *
 * `modulo` is the remainder of truncated division, as Java's `%`: its sign is the sign of `a`, so `modulo(-7, 3)` is
 * `-1`, not `2`. `formatted` never uses an exponent, and never shows a non-zero result as `0`.
 *
 * A result that is not a finite number (an overflow such as `10^400`, or an undefined power such as
 * `(-8)^(1/3)`) is reported as an error, as division by zero is. The formatted text always uses `.` as the
 * decimal separator and ASCII digits, whatever the JVM's default locale is.
 *
 * @example
 * {{{
 * import org.llm4s.toolapi.ToolRegistry
 * import org.llm4s.toolapi.builtin.core.CalculatorTool
 *
 * for {
 *   calculator <- CalculatorTool.toolSafe
 *   registry   <- ToolRegistry.of(Seq(calculator))
 * } yield registry
 * }}}
 */
object CalculatorTool {

  private val schema = Schema
    .`object`[Map[String, Any]]("Calculator parameters")
    .withProperty(
      Schema.property(
        "operation",
        Schema
          .string("Mathematical operation to perform")
          .withEnum(
            Seq("add", "subtract", "multiply", "divide", "power", "sqrt", "percentage", "abs", "min", "max", "modulo")
          )
      )
    )
    .withProperty(
      Schema.property(
        "a",
        Schema.number("First operand (required for all operations)")
      )
    )
    .withProperty(
      Schema.property(
        "b",
        Schema.number("Second operand (required for binary operations, optional for unary like sqrt/abs)"),
        required = false
      )
    )

  /**
   * The calculator tool instance, returning a Result for safe error handling.
   */
  val toolSafe: Result[ToolFunction[CalculatorResult]] =
    ToolBuilder[CalculatorResult](
      name = "calculator",
      description = "Perform mathematical calculations. Supports: add, subtract, multiply, divide, " +
        "power (a^b), sqrt (square root of a), percentage (a% of b), abs (absolute value of a), " +
        "min (minimum of a and b), max (maximum of a and b), modulo (the remainder of a / b, with the sign of a). " +
        "A result that overflows or is undefined (infinite or not a number) is reported as an error.",
      schema = schema
    ).withHandler { extractor =>
      for {
        operation <- extractor.getString("operation")
        a         <- extractor.getDouble("a")
        bOpt      <- extractor.getOptionalDouble("b")
        result    <- calculate(operation, a, bOpt).left.map(ToolHandlerError.failed)
      } yield result
    }.build()
      .map(org.llm4s.toolapi.builtin.BuiltinToolHints.register(_, org.llm4s.toolapi.builtin.BuiltinToolHints.Pure))

  private def calculate(operation: String, a: Double, bOpt: Option[Double]): Either[String, CalculatorResult] = {
    def requireB: Either[String, Double] =
      bOpt.toRight(s"Operation '$operation' requires two operands (a and b)")

    val result: Either[String, Double] = operation.toLowerCase(java.util.Locale.ROOT) match {
      case "add" =>
        requireB.map(b => a + b)

      case "subtract" =>
        requireB.map(b => a - b)

      case "multiply" =>
        requireB.map(b => a * b)

      case "divide" =>
        requireB.flatMap { b =>
          if (b == 0) Left("Division by zero")
          else Right(a / b)
        }

      case "power" =>
        requireB.map(b => math.pow(a, b))

      case "sqrt" =>
        if (a < 0) Left("Cannot compute square root of negative number")
        else Right(math.sqrt(a))

      case "percentage" =>
        // Calculate a% of b (e.g., 15% of 200 = 30)
        requireB.map(b => (a / 100.0) * b)

      case "abs" =>
        Right(math.abs(a))

      case "min" =>
        requireB.map(b => math.min(a, b))

      case "max" =>
        requireB.map(b => math.max(a, b))

      case "modulo" =>
        requireB.flatMap { b =>
          if (b == 0) Left("Modulo by zero")
          else Right(a % b)
        }

      case other =>
        Left(
          s"Unknown operation: $other. Supported: add, subtract, multiply, divide, power, sqrt, percentage, abs, min, max, modulo"
        )
    }

    val finiteResult: Either[String, Double] = result.flatMap { r =>
      if (r.isNaN || r.isInfinite) Left("Result is not a finite number (overflow or an undefined operation)")
      else Right(r)
    }

    finiteResult.map { r =>
      val expression = operation.toLowerCase(java.util.Locale.ROOT) match {
        case "add"        => s"$a + ${bOpt.getOrElse(0)}"
        case "subtract"   => s"$a - ${bOpt.getOrElse(0)}"
        case "multiply"   => s"$a * ${bOpt.getOrElse(0)}"
        case "divide"     => s"$a / ${bOpt.getOrElse(0)}"
        case "power"      => s"$a ^ ${bOpt.getOrElse(0)}"
        case "sqrt"       => s"sqrt($a)"
        case "percentage" => s"$a% of ${bOpt.getOrElse(0)}"
        case "abs"        => s"abs($a)"
        case "min"        => s"min($a, ${bOpt.getOrElse(0)})"
        case "max"        => s"max($a, ${bOpt.getOrElse(0)})"
        case "modulo"     => s"$a mod ${bOpt.getOrElse(0)}"
        case _            => s"$operation($a${bOpt.map(b => s", $b").getOrElse("")})"
      }

      val formatted = plain(r)

      CalculatorResult(
        expression = expression,
        result = r,
        formatted = formatted
      )
    }
  }

  /**
   * `r` as text, never in exponent form (#3065): a whole number as its exact digits (`power(2, 63)` is
   * `9223372036854775808`, not `Long.MaxValue`); anything else rounded to six decimal places with trailing zeros
   * dropped, unless that would show a non-zero result as `0`, when it keeps six significant digits instead (`1.0E-7`
   * is `0.0000001`). ASCII digits and `.`, whatever the default locale; `result` keeps the full value.
   */
  private[core] def plain(r: Double): String =
    if (r == math.rint(r)) new java.math.BigDecimal(r).toPlainString
    else {
      val exact   = java.math.BigDecimal.valueOf(r)
      val rounded = exact.setScale(6, java.math.RoundingMode.HALF_UP)
      val shown =
        if (rounded.signum == 0) exact.round(new java.math.MathContext(6, java.math.RoundingMode.HALF_UP)) else rounded
      val text = shown.stripTrailingZeros.toPlainString
      if (text == "-0") "0" else text
    }
}
