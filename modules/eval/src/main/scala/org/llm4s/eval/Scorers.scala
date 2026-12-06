package org.llm4s.eval

import org.llm4s.annotation.Experimental
import org.llm4s.error.{ LLMError, ValidationError }
import org.llm4s.eval.dataset.{ Example, JsonSchemaValidator }
import org.llm4s.llmconnect.JsonReply
import org.llm4s.types.Result

import java.util.Locale
import java.util.regex.{ Pattern, PatternSyntaxException }
import scala.util.Try

/** The deterministic scorers (docs/design/llm4s-eval.md, "Scorers"). */
@Experimental
object Scorers {

  /**
   * Passes an output equal to the case's reference, character for character (no trimming, no case folding), and fails
   * any other. A case with no reference is an error, not a fail. Named `exact_match`.
   */
  def exactMatch[I]: Scorer[I, String, String] = new ExactMatch[I]("exact_match")

  /**
   * Passes an output that contains the case's reference, as given (no trimming, no case folding). A case with no
   * reference is an error, not a fail. Named `contains_reference`.
   */
  def containsReference[I]: Scorer[I, String, String] = new ContainsReference[I]("contains_reference")

  /**
   * Passes an output that contains `needle`, as given, whatever the case's reference. Named `contains.` and the needle
   * lowercased, every character outside `[a-z0-9_.-]` replaced by `_` (`contains("Refund")` is `contains.refund`); the
   * fingerprint's version pins the exact needle.
   */
  def contains[I, R](needle: String): Scorer[I, R, String] =
    new Check[I, R](s"contains.${ScorerNames.part(needle)}", ScorerNames.version(needle), _ => Right(()))((output, _) =>
      if (output.contains(needle)) None else Some(s"does not contain '$needle'")
    )

  /**
   * Passes an output in which `pattern` (a `java.util.regex` pattern) is found anywhere; anchor it with `^` and `$` to
   * match the whole output. Named `regex.` and the first 8 hex digits of the pattern's sha-256. A pattern that does not
   * compile is an error on every case.
   */
  def regex[I, R](pattern: String): Scorer[I, R, String] = {
    val compiled = Try(Pattern.compile(pattern)).toEither.left.map {
      case e: PatternSyntaxException => e.getDescription
      case e                         => LLMError.describeCause(e)
    }
    val hash = ScorerNames.shortHash(pattern)
    new Check[I, R](
      s"regex.$hash",
      s"1-$hash",
      _ =>
        compiled.left
          .map(why => ValidationError("pattern", s"the pattern '$pattern' does not compile: $why"))
          .map(_ => ())
    )((output, _) =>
      compiled.toOption.flatMap(p => if (p.matcher(output).find()) None else Some(s"does not match /$pattern/"))
    )
  }

  /**
   * Passes an output whose JSON meets `schema`, checked by the module's `JsonSchemaValidator` (`type`, `required`,
   * `properties`, `items`, `enum`). The JSON is found as llm4s reads a model's reply (core's `JsonReply`: past a
   * Markdown fence or prose), so the check sees what an application reading the reply would; an output with no JSON
   * fails. Named `json_schema.` and the first 8 hex digits of the sha-256 of the schema's canonical JSON.
   */
  def jsonSchema[I, R](schema: ujson.Value): Scorer[I, R, String] = {
    val text = CanonicalJson.write(schema)
    val hash = ScorerNames.shortHash(text)
    new Check[I, R](s"json_schema.$hash", s"1-$hash", _ => Right(()))((output, _) =>
      JsonReply.parse(output) match {
        case Left(_) => Some("the output is not JSON")
        case Right(json) =>
          JsonSchemaValidator.validate(json, schema).left.toOption.map(errors => errors.mkString("; "))
      }
    )
  }

  /**
   * Passes an output whose number is within `tolerance` of the reference's: both are read, trimmed, as decimal numbers
   * (`42`, `42.0`, `-1e3`), and compared exactly, ends included. An output that is not a number fails; a reference
   * that is not one, or none, is an error, and so is a `tolerance` that is negative or not a number. Named
   * `numeric_tolerance.` and the tolerance.
   */
  def numericTolerance[I](tolerance: Double): Scorer[I, String, String] = {
    val text = CanonicalJson.write(ujson.Num(tolerance)).stripPrefix("\"").stripSuffix("\"")
    val usable =
      if (tolerance.isNaN || tolerance.isInfinite || tolerance < 0)
        Left(ValidationError("tolerance", s"a tolerance is a finite number of at least 0, but was $tolerance"))
      else Right(BigDecimal(tolerance))
    new Check[I, String](
      s"numeric_tolerance.${ScorerNames.part(text)}",
      ScorerNames.version(text),
      e =>
        usable.flatMap(_ =>
          e.referenceOutput
            .toRight(ValidationError("referenceOutput", "the case has no reference output"))
            .flatMap(ref =>
              number(ref)
                .toRight(ValidationError("referenceOutput", s"the reference '$ref' is not a number"))
                .map(_ => ())
            )
        )
    )((output, e) =>
      (number(output), e.referenceOutput.flatMap(number), usable.toOption) match {
        case (None, _, _) => Some(s"the output '$output' is not a number")
        case (Some(o), Some(r), Some(t)) =>
          if ((o - r).abs <= t) None else Some(s"${o.bigDecimal.toPlainString} is not within $text of $r")
        case _ => Some("unreachable: checked before scoring")
      }
    )
  }

  private def number(text: String): Option[BigDecimal] = Try(BigDecimal(text.trim)).toOption

  final private class ExactMatch[I](val name: String) extends Scorer[I, String, String] {
    val kind: ScorerKind               = ScorerKind.Deterministic
    val fingerprint: ScorerFingerprint = ScorerFingerprint(name, "1")

    def named(n: String): Scorer[I, String, String] = new ExactMatch[I](n)

    def score(example: Example[I, String], output: String, context: CaseContext): Result[Score] =
      example.referenceOutput match {
        case None                       => Left(ValidationError("referenceOutput", "the case has no reference output"))
        case Some(ref) if ref == output => Right(Score.pass())
        case Some(_)                    => Right(Score.fail(Some("does not match the reference")))
      }
  }

  final private class ContainsReference[I](val name: String) extends Scorer[I, String, String] {
    val kind: ScorerKind               = ScorerKind.Deterministic
    val fingerprint: ScorerFingerprint = ScorerFingerprint(name, "1")

    def named(n: String): Scorer[I, String, String] = new ContainsReference[I](n)

    def score(example: Example[I, String], output: String, context: CaseContext): Result[Score] =
      example.referenceOutput match {
        case None => Left(ValidationError("referenceOutput", "the case has no reference output"))
        case Some(ref) if output.contains(ref) => Right(Score.pass())
        case Some(_)                           => Right(Score.fail(Some("does not contain the reference")))
      }
  }

  /**
   * A pass/fail check: `refuse` is an error (the scorer or the case cannot be scored); `failure` is why the output
   * fails, or `None` when it passes.
   */
  final private class Check[I, R](val name: String, version: String, refuse: Example[I, R] => Result[Unit])(
    failure: (String, Example[I, R]) => Option[String]
  ) extends Scorer[I, R, String] {
    val kind: ScorerKind               = ScorerKind.Deterministic
    val fingerprint: ScorerFingerprint = ScorerFingerprint(name, version)

    def named(n: String): Scorer[I, R, String] = new Check[I, R](n, version, refuse)(failure)

    def score(example: Example[I, R], output: String, context: CaseContext): Result[Score] =
      refuse(example).map(_ => failure(output, example).fold(Score.pass())(why => Score.fail(Some(why))))
  }
}

/** How llm4s's scorers name themselves (docs/design/llm4s-eval.md, "Scorers", "Names"). */
private[eval] object ScorerNames {

  private def legal(c: Char): Boolean =
    (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '.' || c == '-'

  /** A parameter as part of a name: lowercased, every character outside `[a-z0-9_.-]` replaced by `_`. */
  def part(parameter: String): String = parameter.toLowerCase(Locale.ROOT).map(c => if (legal(c)) c else '_')

  /** The first 8 hex digits of the sha-256 of `text`'s UTF-8. */
  def shortHash(text: String): String = Hashing.sha256Hex(text).take(8)

  /** Version 1 of a scorer with this parameter: `1-` and the parameter's short hash, so the exact parameter is pinned. */
  def version(parameter: String): String = s"1-${shortHash(parameter)}"
}
