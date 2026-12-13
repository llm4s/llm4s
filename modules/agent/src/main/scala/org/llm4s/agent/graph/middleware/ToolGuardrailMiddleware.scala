package org.llm4s.agent.graph.middleware

import org.llm4s.agent.AgentId
import org.llm4s.agent.graph.tool.{ ToolContent, ToolContext, ToolOutcome }
import org.llm4s.agent.guardrails.{ ComposedGuardrail, Guardrail, SerializedFormCheck }
import org.llm4s.types.Result
import org.llm4s.annotation.Experimental
import org.llm4s.llmconnect.model.ContentPart

/**
 * Guardrails over what tools return, and optionally over what the model asks them to do (#3307): the place for PII
 * masking or prompt-injection detection on fetched web content, which the agent's input and output guardrails never
 * see. Put it with `withMiddleware`; it wraps every tool call of the agent.
 *
 *  - '''Results.''' Each successful call's result text passes through `results` in order, each seeing the text the one
 *    before left, as input guardrails do. A rewrite replaces the result: a JSON result becomes the rewritten text as
 *    a JSON string (its structure is the guardrail's to keep), and each text part of a multi-part result is checked
 *    on its own, other parts kept. A refusal replaces the result with a refusal the model sees -
 *    `ToolOutcome.Error`, naming the guardrail - and the run goes on: a tool's content is not the user's turn, so it
 *    does not end the run `Blocked`. Errors, questions and approvals are passed through unchecked.
 *  - '''Escaped strings.''' JSON text writes a newline, tab or quote inside a string as an escape, which a guardrail
 *    that expects the character itself does not match. So a JSON result that is not a bare string, and a call's
 *    arguments, whose strings (keys included) hold such a character get a second pass once the first has passed them:
 *    the guardrails see the same JSON with its strings written as they are, and a refusal there refuses too. That
 *    pass only refuses: a rewrite in it is dropped, and what is returned is what the first pass left. It is for what
 *    the text says, so a `JSONValidator` or `LengthCheck`, alone, inside a `CompositeGuardrail` or behind
 *    `InputGuardrail.from` / `OutputGuardrail.from`, passes it, having checked the JSON text. A guardrail of your
 *    own that checks the JSON's form, or that wraps one of those two, sees both.
 *
 * What the model sees is what the thread stores: the rewritten or refused result is the call's outcome, so its tool
 * message, its durable event and every checkpoint after it hold that, never the original. A guardrail that fails
 * without refusing (a judge whose provider call failed) refuses too, closed. A judge's model calls are counted in the
 * run's usage under the middleware's id.
 *
 * @param results   guardrails over each successful result's text
 * @param arguments guardrails over each call's arguments, as JSON text; none by default
 */
@Experimental
final class ToolGuardrailMiddleware(
  results: Seq[Guardrail[String]],
  arguments: Seq[Guardrail[String]] = Seq.empty,
  val id: MiddlewareId = MiddlewareId("tool-guardrails")
) extends AgentMiddleware:

  override def wrapToolCall(request: ToolCallRequest, context: ToolContext)(next: () => ToolOutcome): ToolOutcome =
    val accounting = new ModelContext(context.run, context.state, AgentId.unsafe(id.value))
    def refused(what: String, why: String) =
      ToolOutcome.Error(s"The ${request.call.name} call was refused by a guardrail over its $what: $why")
    // What the guardrails would refuse in `value`'s strings as they are written, which its JSON text escapes.
    def unescapedRefusal(guardrails: Seq[Guardrail[String]], value: ujson.Value): Option[String] =
      Some(unescaped(value))
        .filter(_ != value.render())
        .flatMap(GuardrailMiddleware.run(guardrails.map(contentChecks), _, accounting).left.toOption)
        .map(_.message)
    val args = request.call.arguments.render()
    GuardrailMiddleware.run(arguments, args, accounting).left.map(_.message).flatMap { checked =>
      if checked != args then Left("a guardrail would rewrite them, and a tool runs with the arguments the model gave")
      else unescapedRefusal(arguments, request.call.arguments).toLeft(())
    } match
      case Left(why) => refused("arguments", why)
      case Right(_) =>
        next() match
          case ToolOutcome.Success(result) =>
            val guarded: Either[String, ToolContent] = result.content match
              case ToolContent.Json(value) =>
                val text = value.strOpt.getOrElse(value.render())
                GuardrailMiddleware.run(results, text, accounting).left.map(_.message).flatMap { checked =>
                  val content = if checked == text then result.content else ToolContent.Json(ujson.Str(checked))
                  value.strOpt.fold(unescapedRefusal(results, value))(_ => None).toLeft(content)
                }
              case ToolContent.Parts(parts) =>
                parts
                  .foldLeft[Either[String, Vector[ContentPart]]](Right(Vector.empty)) {
                    case (Right(done), part: ContentPart.Text) =>
                      GuardrailMiddleware
                        .run(results, part.text, accounting)
                        .left
                        .map(_.message)
                        .map(text => done :+ (if text == part.text then part else ContentPart.Text(text)))
                    case (Right(done), other) => Right(done :+ other)
                    case (failed, _)          => failed
                  }
                  .map(ToolContent.Parts(_))
            guarded match
              case Left(why)      => refused("result", why)
              case Right(content) => ToolOutcome.Success(result.withContent(content))
          case other => other

  /** `value`'s JSON text with every string and key written as it is, not escaped: what a guardrail matching whitespace or quotes must see. */
  private def unescaped(value: ujson.Value): String = value match
    case ujson.Str(text)   => s"\"$text\""
    case ujson.Obj(fields) => fields.map((key, field) => s"\"$key\":${unescaped(field)}").mkString("{", ",", "}")
    case ujson.Arr(items)  => items.map(unescaped).mkString("[", ",", "]")
    case other             => other.render()

  /**
   * `guardrail` for the unescaped text, which is not JSON and not the value's length: each check of the text's form,
   * at any depth of composition, passes it, having checked the JSON text already.
   */
  private def contentChecks(guardrail: Guardrail[String]): Guardrail[String] = guardrail match
    case _: SerializedFormCheck =>
      new Guardrail[String]:
        val name                                    = guardrail.name
        def validate(value: String): Result[String] = Right(value)
    case composed: ComposedGuardrail[String @unchecked] => composed.mapMembers(contentChecks)
    case other                                          => other
