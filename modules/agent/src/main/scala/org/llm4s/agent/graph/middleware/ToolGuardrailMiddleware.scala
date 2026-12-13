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
 *    arguments, whose strings (keys included) hold such a character are guarded twice: first as the same JSON with
 *    its strings written as they are, then as the JSON text. A refusal of either refuses; a rewrite of the first
 *    becomes the result, as a JSON string. That first form is for what the text says: a `JSONValidator` or
 *    `LengthCheck`, alone or inside a `CompositeGuardrail`, checks the JSON text in both passes. A guardrail of your
 *    own that checks the JSON's form (a `RegexValidator` over its shape, a parser) sees both forms.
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
    // each view of the text through every guardrail; the first view a guardrail refuses or rewrites ends it
    def guard(guardrails: Seq[Guardrail[String]], views: Seq[String]): Either[String, Option[String]] =
      views.foldLeft[Either[String, Option[String]]](Right(None)) {
        case (Right(None), view) =>
          // the last view is the JSON text itself, guarded as it always was
          GuardrailMiddleware
            .run(if view == views.last then guardrails else guardrails.map(formChecksOn(views.last)), view, accounting)
            .left
            .map(_.message)
            .map(Some(_).filter(_ != view))
        case (done, _) => done
      }
    guard(arguments, views(request.call.arguments)) match
      case Left(why) => refused("arguments", why)
      case Right(Some(_)) =>
        refused("arguments", "a guardrail would rewrite them, and a tool runs with the arguments the model gave")
      case Right(None) =>
        next() match
          case ToolOutcome.Success(result) =>
            val guarded: Either[String, ToolContent] = result.content match
              case ToolContent.Json(value) =>
                guard(results, value.strOpt.map(Seq(_)).getOrElse(views(value)))
                  .map(_.fold(result.content)(rewritten => ToolContent.Json(ujson.Str(rewritten))))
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

  /**
   * The texts `value` is guarded as: its JSON text, and before it, when it differs, the same JSON with every string
   * and key written as it is instead of escaped, which is what a guardrail matching whitespace or quotes must see.
   */
  private def views(value: ujson.Value): Seq[String] =
    def raw(value: ujson.Value): String = value match
      case ujson.Str(text)   => s"\"$text\""
      case ujson.Obj(fields) => fields.map((key, field) => s"\"$key\":${raw(field)}").mkString("{", ",", "}")
      case ujson.Arr(items)  => items.map(raw).mkString("[", ",", "]")
      case other             => other.render()
    Seq(raw(value), value.render()).distinct

  /**
   * `guardrail` with each check of the text's form, at any depth of composition, checking `serialized` (the JSON
   * text) whatever text it is given, and passing that text on unchanged.
   */
  private def formChecksOn(serialized: String)(guardrail: Guardrail[String]): Guardrail[String] = guardrail match
    case _: SerializedFormCheck =>
      new Guardrail[String]:
        val name                                    = guardrail.name
        def validate(value: String): Result[String] = guardrail.validate(serialized).map(_ => value)
        override def validateIn(value: String, context: UsageAccounting): Result[String] =
          guardrail.validateIn(serialized, context).map(_ => value)
    case composed: ComposedGuardrail[String @unchecked] => composed.mapMembers(formChecksOn(serialized))
    case other                                          => other
