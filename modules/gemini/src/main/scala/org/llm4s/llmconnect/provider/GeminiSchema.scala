package org.llm4s.llmconnect.provider

import org.llm4s.toolapi.ToolFunction

import java.util.Locale

/**
 * Where a JSON Schema goes in a request, for [[GeminiClient]] and [[VertexAIClient]].
 *
 * Both APIs take a tool's arguments and a response schema in one of two fields. `parameters` and `responseSchema` hold
 * Google's `Schema` message, a subset of OpenAPI 3.0: one `type` per schema, an `enum` of strings only, and no
 * `exclusiveMinimum`, `multipleOf`, `uniqueItems`, `const`, `$ref`, ... Any other keyword is a 400 for the whole
 * request ("Unknown name ... Cannot find field"), so one tool with a nullable argument fails every call it is offered
 * on. `parametersJsonSchema` and `responseJsonSchema` hold JSON Schema itself.
 *
 * A schema the `Schema` message can hold is sent there, a nullable one with its `nullable: true`; any other is sent as
 * the JSON Schema it is.
 */
private[provider] object GeminiSchema {

  /** The `Schema` message of one API: the values of its `type`, and its fields. */
  enum Api(private[GeminiSchema] val types: Set[String], private[GeminiSchema] val fields: Set[String]) {

    /** `google.ai.generativelanguage.v1beta.Schema`. */
    case Gemini extends Api(CommonTypes + "null", CommonFields)

    /**
     * `google.cloud.aiplatform.v1.Schema`, which has `additionalProperties`, a reference (`ref`, to an entry of `defs`)
     * and no null type.
     */
    case Vertex extends Api(CommonTypes, CommonFields ++ Set("additionalProperties", "ref", "defs"))
  }

  private def CommonTypes: Set[String] = Set("string", "number", "integer", "boolean", "array", "object")

  private def CommonFields: Set[String] = Set(
    "type",
    "format",
    "title",
    "description",
    "nullable",
    "enum",
    "items",
    "minItems",
    "maxItems",
    "properties",
    "propertyOrdering",
    "required",
    "minProperties",
    "maxProperties",
    "minimum",
    "maximum",
    "minLength",
    "maxLength",
    "pattern",
    "example",
    "default",
    "anyOf"
  )

  /**
   * Whether `api`'s `Schema` message can hold `schema`, at every level. A field may be written as the proto names it
   * (`property_ordering`, `any_of`), as protobuf's JSON format accepts.
   */
  def fits(schema: ujson.Value, api: Api): Boolean =
    schema.objOpt.exists(_.forall { case (written, value) =>
      camelCase(written) match {
        case "type"       => value.strOpt.exists(t => api.types.contains(t.toLowerCase(Locale.ROOT)))
        case "enum"       => value.arrOpt.exists(_.forall(_.strOpt.isDefined))
        case "items"      => fits(value, api)
        case "properties" => value.objOpt.exists(_.values.forall(fits(_, api)))
        case "anyOf"      => value.arrOpt.exists(_.forall(fits(_, api)))
        case "defs"       => api.fields.contains("defs") && value.objOpt.exists(_.values.forall(fits(_, api)))
        case keyword      => api.fields.contains(keyword)
      }
    })

  /** `any_of` as `anyOf`; an empty component is not part of a proto field name. */
  private def camelCase(name: String): String =
    if (!name.contains('_')) name
    else {
      val parts = name.split("_", -1)
      if (parts.contains("")) name
      else parts.head + parts.tail.map(_.capitalize).mkString
    }

  /**
   * `tool` as a function declaration. In `parameters`, `strict` and `additionalProperties` are left out;
   * `parametersJsonSchema` takes the latter.
   */
  def functionDeclaration(tool: ToolFunction[_], api: Api): ujson.Obj = {
    val schema = ujson.copy(tool.schema.toJsonSchema(false))
    schema.obj.remove("strict")

    val reduced = ujson.copy(schema)
    GeminiReply.stripAdditionalProperties(reduced)
    markNullable(reduced)

    val (field, sent) = if (fits(reduced, api)) "parameters" -> reduced else "parametersJsonSchema" -> schema
    ujson.Obj("name" -> tool.name, "description" -> tool.description, field -> sent)
  }

  /**
   * The `generationConfig` field that asks for a reply matching `schema`. The Gemini API's `Schema` has no
   * `additionalProperties`: `false`, which `completeStructured` writes on every object, is left out, since a reply
   * holds only the properties listed; any other value needs JSON Schema.
   */
  def responseSchema(schema: ujson.Value, api: Api): (String, ujson.Value) = {
    val reduced = ujson.copy(schema)
    if (api == Api.Gemini) GeminiReply.stripAdditionalProperties(reduced, _ == ujson.False)
    markNullable(reduced)
    if (fits(reduced, api)) "responseSchema" -> reduced else "responseJsonSchema" -> schema
  }

  /** Rewrites `"type": [T, "null"]` as the `Schema` message has it, `"type": T, "nullable": true`, at every level. */
  private def markNullable(json: ujson.Value): Unit =
    json.objOpt.foreach { schema =>
      schema.get("type").flatMap(_.arrOpt).foreach { types =>
        val (nulls, others) = types.toList.partition(_ == ujson.Str("null"))
        if (nulls.nonEmpty && others.size == 1) {
          schema("type") = others.head
          schema("nullable") = ujson.True
          // a nullable enum lists null as well
          schema.get("enum").flatMap(_.arrOpt).foreach { values =>
            schema("enum") = ujson.Arr.from(values.filterNot(_.isNull))
          }
        }
      }
      schema.get("items").foreach(markNullable)
      schema.get("properties").flatMap(_.objOpt).foreach(_.values.foreach(markNullable))
      schema.get("anyOf").flatMap(_.arrOpt).foreach(_.foreach(markNullable))
      schema.get("defs").flatMap(_.objOpt).foreach(_.values.foreach(markNullable))
    }
}
