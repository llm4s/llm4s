package org.llm4s.llmconnect.provider

import com.anthropic.core.ObjectMappers
import com.anthropic.models.messages.JsonOutputFormat
import org.llm4s.llmconnect.model.{ CompletionOptions, RequestAdjustment, RequestOption, ResponseFormat }

import scala.util.Try

/**
 * How `CompletionOptions.responseFormat` reaches the Messages API (#3133).
 *
 * A `JsonSchema` goes as `output_config.format` (`{"type": "json_schema", "schema": ...}`), which Anthropic enforces,
 * to a model that takes structured outputs ([[AnthropicModelRules.takesStructuredOutput]]). The schema is fitted to
 * what Anthropic accepts: each object gets `additionalProperties: false`, and the keywords it refuses (numeric and
 * length bounds) are removed, reported `Adjusted`. Any other model, and `ResponseFormat.Json`, which has no schema to
 * send, gets an instruction in the system prompt instead, reported `Adjusted` too, since nothing enforces it.
 */
private[provider] object AnthropicStructuredOutput {

  /** The `output_config.format` to send, if any, and what was not sent as asked. */
  final case class Plan(format: Option[JsonOutputFormat], adjustments: List[RequestAdjustment]) {

    /** Whether the format goes natively, so the system prompt carries no JSON instruction. */
    def native: Boolean = format.isDefined
  }

  /**
   * The keywords Anthropic's structured outputs refuse in a schema (a 400): numeric bounds, string lengths, and
   * every array constraint but `minItems` 0 or 1 ("JSON Schema limitations" in Anthropic's structured outputs
   * guide). `pattern`, `enum`, `const` and `format` are kept.
   */
  private[provider] val Unsupported: Set[String] = Set(
    "minimum",
    "maximum",
    "exclusiveMinimum",
    "exclusiveMaximum",
    "multipleOf",
    "minLength",
    "maxLength",
    "maxItems",
    // array constraints beyond `minItems` 0 or 1 are refused too (#3342 review)
    "uniqueItems",
    "contains",
    "minContains",
    "maxContains",
    "minProperties",
    "maxProperties"
  )

  private val PromptOnly = "a system-prompt instruction"

  def plan(model: String, options: CompletionOptions): Plan =
    options.responseFormat match {
      case None => Plan(None, Nil)
      case Some(ResponseFormat.Json) =>
        Plan(
          None,
          List(
            RequestAdjustment.Adjusted(
              RequestOption.ResponseFormat,
              "Json",
              PromptOnly,
              "Anthropic has no JSON mode without a schema; nothing enforces the format"
            )
          )
        )
      case Some(js: ResponseFormat.JsonSchema) if AnthropicModelRules.takesStructuredOutput(model) =>
        val (schema, removed) = fitted(js.schema)
        Try(ObjectMappers.jsonMapper().readValue(schema.render(), classOf[JsonOutputFormat.Schema])).toOption match {
          case None => promptOnly(model)
          case Some(parsed) =>
            val report = Option
              .when(removed.nonEmpty)(
                RequestAdjustment.Adjusted(
                  RequestOption.ResponseFormat,
                  "JsonSchema",
                  s"JsonSchema without ${removed.toList.sorted.mkString(", ")}",
                  "Anthropic's structured outputs take no numeric, length or array bounds; the reply is not checked for them"
                )
              )
              .toList
            Plan(Some(JsonOutputFormat.builder().schema(parsed).build()), report)
        }
      case Some(_: ResponseFormat.JsonSchema) => promptOnly(model)
    }

  private def promptOnly(model: String): Plan =
    Plan(
      None,
      List(
        RequestAdjustment.Adjusted(
          RequestOption.ResponseFormat,
          "JsonSchema",
          PromptOnly,
          s"$model takes no output_config.format; nothing enforces the schema"
        )
      )
    )

  /** `schema` as Anthropic takes it, and the keywords removed from it. */
  private[provider] def fitted(schema: ujson.Value): (ujson.Value, Set[String]) = {
    val copy    = ujson.copy(schema)
    val removed = scala.collection.mutable.Set.empty[String]

    def walk(node: ujson.Value): Unit = node.objOpt.foreach { obj =>
      Unsupported.foreach(k => if (obj.remove(k).isDefined) removed += k)
      // only 0 or 1 is taken as minItems
      obj.get("minItems").flatMap(_.numOpt).filter(_ > 1).foreach { _ =>
        obj.remove("minItems"); removed += "minItems"
      }
      val isObject = obj.get("type").exists {
        case ujson.Str("object") => true
        case ujson.Arr(types)    => types.contains(ujson.Str("object"))
        case _                   => false
      } || obj.contains("properties")
      if (isObject) obj("additionalProperties") = false
      obj.get("properties").flatMap(_.objOpt).foreach(_.values.foreach(walk))
      Seq("items", "not", "if", "then", "else").flatMap(obj.get).foreach {
        case ujson.Arr(values) => values.foreach(walk)
        case other             => walk(other)
      }
      Seq("anyOf", "allOf", "oneOf", "prefixItems").flatMap(obj.get).flatMap(_.arrOpt).foreach(_.foreach(walk))
      Seq("$defs", "definitions").flatMap(obj.get).flatMap(_.objOpt).foreach(_.values.foreach(walk))
    }

    walk(copy)
    (copy, removed.toSet)
  }
}
