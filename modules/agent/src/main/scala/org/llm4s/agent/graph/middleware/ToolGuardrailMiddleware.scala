package org.llm4s.agent.graph.middleware

import org.llm4s.agent.AgentId
import org.llm4s.agent.graph.tool.{ ToolContent, ToolContext, ToolOutcome }
import org.llm4s.agent.guardrails.Guardrail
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
 *  - '''Arguments.''' With `arguments`, the call's arguments, as JSON text, pass through them before the tool runs. A
 *    refusal, or a rewrite (a middleware cannot change the arguments a tool runs with), refuses the call the same way,
 *    and the tool does not run.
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
    val args = request.call.arguments.render()
    GuardrailMiddleware.run(arguments, args, accounting) match
      case Left(error) => refused("arguments", error.message)
      case Right(checked) if checked != args =>
        refused("arguments", "a guardrail would rewrite them, and a tool runs with the arguments the model gave")
      case Right(_) =>
        next() match
          case ToolOutcome.Success(result) =>
            val guarded: Either[String, ToolContent] = result.content match
              case ToolContent.Json(value) =>
                val text = value.strOpt.getOrElse(value.render())
                GuardrailMiddleware.run(results, text, accounting) match
                  case Left(error)                 => Left(error.message)
                  case Right(same) if same == text => Right(result.content)
                  case Right(rewritten)            => Right(ToolContent.Json(ujson.Str(rewritten)))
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
