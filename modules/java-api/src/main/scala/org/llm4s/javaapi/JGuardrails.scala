package org.llm4s.javaapi

import org.llm4s.agent.guardrails.{ InputGuardrail, OutputGuardrail }
import org.llm4s.agent.guardrails.builtin.{ JSONValidator, LengthCheck, ProfanityFilter, RegexValidator }
import org.llm4s.error.{ CancelledError, LLMError, Safety, UnknownError, ValidationError }
import org.llm4s.types.Result

import java.util.Objects
import java.util.concurrent.{ CompletionException, ExecutionException }

/**
 * A guardrail that checks an agent's final answer, for [[JAgentBuilder.outputGuardrails]] (#2476). Obtain one
 * from [[JGuardrails]]. A [[JGuardrail]] checks the answer too, and the query as well.
 */
sealed class JOutputGuardrail private[javaapi] (
  token: FacadeToken,
  private[javaapi] val output: Result[OutputGuardrail]
) {

  FacadeToken.check(token, "JOutputGuardrail")

  /** The guardrail's name, as a blocked turn's `status().guardrail()` reports it; empty for one that was refused. */
  def name(): String = output.fold(_ => "", _.name)

  override def toString: String =
    s"${getClass.getSimpleName}(${output.fold(e => s"invalid: ${e.message}", _.name)})"
}

/**
 * A guardrail that checks an agent's query, for [[JAgentBuilder.inputGuardrails]], or its final answer, for
 * [[JAgentBuilder.outputGuardrails]] (#2476). Obtain one from [[JGuardrails]].
 */
final class JGuardrail private[javaapi] (
  token: FacadeToken,
  private[javaapi] val input: Result[InputGuardrail & OutputGuardrail]
) extends JOutputGuardrail(token, input)

/**
 * The built-in guardrails, and [[custom]] for one written in Java (#4500), for an agent built with
 * [[Llm4s.agentBuilder]] (#2476).
 *
 * {{{
 * Llm4s.agentBuilder("support", client)
 *     .inputGuardrails(List.of(JGuardrails.length(1, 10_000), JGuardrails.profanity()))
 *     .outputGuardrails(List.of(JGuardrails.json()))
 * }}}
 *
 * A guardrail that fails blocks the turn: it ends with status `BLOCKED`, naming the guardrail and its reason, and the
 * conversation stays usable. No factory throws: an invalid argument (a negative length, a `null` pattern) gives a
 * guardrail that the agent's `build()` refuses with a failed result naming the argument.
 */
object JGuardrails {

  /** Text between `min` and `max` characters long, inclusive. `min` must be at least 0 and `max` at least `min`. */
  def length(min: Int, max: Int): JGuardrail =
    guardrail(
      if (min < 0) Left(ValidationError.invalid("min", s"must be at least 0, was $min"))
      else if (max < min) Left(ValidationError.invalid("max", s"must be at least min ($min), was $max"))
      else Right(LengthCheck(min, max))
    )

  /**
   * Text that contains no word of the built-in word list, compared without regard to case. The list is deliberately
   * minimal: use it as an example of a word filter, not as a production profanity list.
   */
  def profanity(): JGuardrail = guardrail(Right(ProfanityFilter()))

  /** Text that contains a match of `pattern`, in `java.util.regex` syntax; an unsafe or invalid pattern fails every text. */
  def regex(pattern: String): JGuardrail =
    guardrail(Option(pattern).toRight(ValidationError.required("pattern")).map(p => RegexValidator(p)))

  /** `regex(pattern)`, reporting `errorMessage` when the text does not match. */
  def regex(pattern: String, errorMessage: String): JGuardrail =
    guardrail(for {
      p <- Option(pattern).toRight(ValidationError.required("pattern"))
      m <- Option(errorMessage).toRight(ValidationError.required("errorMessage"))
    } yield RegexValidator(p, m))

  /** An answer that is valid JSON. It checks answers only, so it goes in `outputGuardrails`. */
  def json(): JOutputGuardrail = new JOutputGuardrail(FacadeToken.INSTANCE, Right(JSONValidator()))

  /**
   * A guardrail of your own (#4500): `check` decides whether a query or an answer passes, is refused or is replaced.
   * The one guardrail serves in `inputGuardrails`, in `outputGuardrails` or in both.
   *
   * {{{
   * JGuardrails.custom("NoSecrets", text -> text.contains("password")
   *     ? JGuardrailResult.block("It mentions a password")
   *     : JGuardrailResult.pass())
   * }}}
   *
   * A check that throws, or returns `null`, lets nothing through: the turn is a failed result ([[JGuardrailCheck]]).
   * One may ask a model through a [[JLlmClient]]; the agent's usage does not count that call.
   *
   * @param name what `status().guardrail()` reports when the check refuses a text; not blank
   */
  def custom(name: String, check: JGuardrailCheck): JGuardrail =
    guardrail(for {
      n <- Option(name).toRight(ValidationError.required("name"))
      _ <- Either.cond(!n.isBlank, (), ValidationError.invalid("name", "must not be blank"))
      c <- Option(check).toRight(ValidationError.required("check"))
    } yield new CustomGuardrail(n, c))

  /** `check` as a Scala guardrail of both sides. */
  final private class CustomGuardrail(val name: String, check: JGuardrailCheck)
      extends InputGuardrail
      with OutputGuardrail {

    override def validate(value: String): Result[String] =
      CancelledError.attempt(s"guardrail $name")(decided(value).left.map(carried)).flatMap { result =>
        if (result.reason.isPresent) Left(ValidationError.invalid("value", result.reason.get))
        else Right(result.replacement.orElse(value))
      }

    // Java's regex engine recurses for some patterns and overflows the stack on a long text, whose length is up to the
    // end user. `Safety` does not catch that fatal error, so it is caught here: the check's frames have unwound by
    // then. Every other fatal error still propagates.
    // scalafix:off DisableSyntax.NoKeywordCatch
    private def decided(value: String): Result[JGuardrailResult] =
      try Safety.safely(Objects.requireNonNull(check.check(value), s"guardrail '$name' returned null"))
      catch {
        case e: StackOverflowError => Left(UnknownError(s"guardrail '$name' overflowed the stack", e))
      }
    // scalafix:on DisableSyntax.NoKeywordCatch

    /**
     * The error an [[LlmException]] carries - a judge's `client.complete(...).get()` throws one, and a future's `join()`
     * or `get()` wraps it - or `error`.
     */
    private def carried(error: LLMError): LLMError = error match {
      case UnknownError(_, e: LlmException) => e.error
      case UnknownError(_, e @ (_: CompletionException | _: ExecutionException)) =>
        e.getCause match {
          case cause: LlmException => cause.error
          case _                   => error
        }
      case other => other
    }

    // both traits define it
    override def transform(text: String): String = text
  }

  private def guardrail(g: Result[InputGuardrail & OutputGuardrail]): JGuardrail =
    new JGuardrail(FacadeToken.INSTANCE, g)
}
