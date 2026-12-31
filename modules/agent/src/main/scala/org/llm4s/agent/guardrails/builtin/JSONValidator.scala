package org.llm4s.agent.guardrails.builtin

import org.llm4s.annotation.Stable
import org.llm4s.agent.guardrails.{ OutputGuardrail, SerializedFormCheck }
import org.llm4s.error.ValidationError
import org.llm4s.types.Result
import org.llm4s.util.BoundedJson

import scala.util.Try

/**
 * Validates that output is valid JSON matching an optional schema.
 *
 * This guardrail ensures that LLM output is properly formatted JSON,
 * which is useful when requesting structured data from the agent.
 *
 * Both schema factories check a deliberately small subset of JSON Schema at the top level:
 *
 *  - `required`: the listed fields must be present on the top-level object.
 *  - `properties.<field>.type`: when a top-level field is present, its value must have that type. The
 *    types are `string`, `number`, `integer` (a number with no fractional part), `boolean`, `object`,
 *    `array` and `null`; a list such as `["string", "null"]` accepts any of its types. A field the
 *    document does not contain is not checked (list it under `required` to demand it).
 *
 * Prefer [[JSONValidator.withNestedSchema]] for new callers: it additionally checks the following:
 *
 *  - `properties.<field>.enum`: when a field is present, its JSON value must equal one of the listed values.
 *  - Nested `properties` and `required` are checked recursively when the field's value is an object.
 *
 * [[JSONValidator.withSchema]] retains the top-level checks only, ignoring nested properties, nested
 * required fields and enums for compatibility.
 *
 * Everything else in a schema is ignored: `items`, `format`, `pattern`, an `enum` that is not an array,
 * and a `type` that is not one of the names above, so a schema this validator cannot judge never rejects output.
 * Mismatches are reported in the order the schema lists the fields, using dotted paths for nested fields.
 *
 * @param schema Optional JSON schema to validate against (minimal subset)
 * @param validateNested Whether to check nested objects and property enums
 */
@Stable
final class JSONValidator private (schema: Option[ujson.Value], validateNested: Boolean)
    extends OutputGuardrail
    with SerializedFormCheck {

  private def this(schema: Option[ujson.Value]) = this(schema, validateNested = false)

  override def validate(value: String): Result[String] =
    // 1) Parse JSON. The output is model text: nested more than 512 levels deep it is refused
    //    before it is parsed, since a value that deep overflows the stack of whatever renders it
    //    (#1562), and is reported as not valid JSON like any other unparseable output
    BoundedJson.read(value) match {
      case Left(error) =>
        Left(
          ValidationError.invalid(
            "output",
            s"Output is not valid JSON: ${error.message}"
          )
        )

      case Right(parsedJson) =>
        // 2) Validate using schema if provided
        schema match {
          case None => Right(value)

          case Some(sch) =>
            validateAgainstSchema(parsedJson, sch) match {
              case None        => Right(value)
              case Some(error) => Left(ValidationError.invalid("output", error))
            }
        }
    }

  /**
   * Validates JSON against schema, returning an error message if validation fails.
   */
  private def validateAgainstSchema(json: ujson.Value, schema: ujson.Value): Option[String] = {
    val requiredKeys = extractRequiredKeys(schema)

    json match {
      case obj: ujson.Obj =>
        val mismatches = objectMismatches(obj, schema, "")
        if (mismatches.isEmpty) None else Some(mismatches.mkString("; "))

      case _ if requiredKeys.isEmpty =>
        // `properties` constrains an object and says nothing about other values, as in JSON Schema.
        None

      case _ =>
        Some(s"Schema requires an object with fields [${requiredKeys.mkString(", ")}], but got a non-object value")
    }
  }

  /** Check required fields before properties, retaining schema order and the path to each object. */
  private def objectMismatches(obj: ujson.Obj, schema: ujson.Value, prefix: String): Seq[String] = {
    val missing = extractRequiredKeys(schema).filterNot(obj.obj.contains).map(prefix + _)
    if (missing.nonEmpty) Seq(s"Missing required JSON fields: ${missing.mkString(", ")}")
    else
      extractProperties(schema).flatMap { case (field, fieldSchema) =>
        obj.obj.get(field).toSeq.flatMap { value =>
          val path = s"$prefix$field"
          val typeMismatch = declaredTypes(fieldSchema)
            .filterNot(expected => expected.exists(matchesType(value, _)))
            .map(expected =>
              s"Field '$path' has type '${typeName(value)}', expected ${expected.map(t => s"'$t'").mkString(" or ")}"
            )
          val enumMismatch =
            if (validateNested)
              Try(fieldSchema.obj).toOption
                .flatMap(_.get("enum"))
                .collect {
                  case ujson.Arr(allowed) if !allowed.contains(value) =>
                    s"Field '$path' must be one of ${allowed.map(v => ujson.write(v)).mkString("[", ", ", "]")}"
                }
            else None
          val nestedMismatches =
            if (validateNested)
              value match {
                case child: ujson.Obj => objectMismatches(child, fieldSchema, s"$path.")
                case _                => Seq.empty
              }
            else Seq.empty
          typeMismatch.toSeq ++ enumMismatch.toSeq ++ nestedMismatches
        }
      }
  }

  /**
   * Extracts the list of required field names from a JSON schema.
   * Looks for: { "required": ["field1", "field2"] }
   */
  private def extractRequiredKeys(schema: ujson.Value): List[String] =
    Try(schema.obj).toOption
      .flatMap(_.get("required"))
      .collect { case ujson.Arr(items) => items.collect { case ujson.Str(s) => s }.toList }
      .getOrElse(List.empty)

  /** Extract the properties in the order the schema lists them. */
  private def extractProperties(schema: ujson.Value): Seq[(String, ujson.Value)] =
    Try(schema.obj).toOption
      .flatMap(_.get("properties"))
      .collect { case ujson.Obj(props) => props.toList }
      .getOrElse(List.empty)

  private def declaredTypes(fieldSchema: ujson.Value): Option[Seq[String]] =
    Try(fieldSchema.obj).toOption
      .flatMap(_.get("type"))
      .flatMap {
        case ujson.Str(t)  => Some(Seq(t))
        case ujson.Arr(ts) => Some(ts.toSeq.collect { case ujson.Str(t) => t }).filter(_.size == ts.size)
        case _             => None
      }
      .filter(types => types.nonEmpty && types.forall(JSONValidator.SUPPORTED_TYPES.contains))

  private def matchesType(value: ujson.Value, expected: String): Boolean =
    (value, expected) match {
      case (_: ujson.Str, "string")   => true
      case (_: ujson.Num, "number")   => true
      case (ujson.Num(n), "integer")  => n.isWhole
      case (_: ujson.Bool, "boolean") => true
      case (_: ujson.Obj, "object")   => true
      case (_: ujson.Arr, "array")    => true
      case (ujson.Null, "null")       => true
      case _                          => false
    }

  /** The JSON type name of a value; every number is a `number`, whole or not. */
  private def typeName(value: ujson.Value): String = value match {
    case _: ujson.Str  => "string"
    case _: ujson.Num  => "number"
    case _: ujson.Bool => "boolean"
    case _: ujson.Obj  => "object"
    case _: ujson.Arr  => "array"
    case ujson.Null    => "null"
  }

  val name: String = "JSONValidator"

  override val description: Option[String] = Some(
    schema match {
      case Some(_) => "Validates output is valid JSON matching schema"
      case None    => "Validates output is valid JSON"
    }
  )
}

object JSONValidator {

  /** The `type` names a schema's properties may declare; see the class Scaladoc. */
  private val SUPPORTED_TYPES: Set[String] =
    Set("string", "number", "integer", "boolean", "object", "array", "null")

  /**
   * Create a JSON validator without schema validation.
   */
  def apply(): JSONValidator = new JSONValidator(None)

  /**
   * Create a JSON validator checking top-level required fields and property types only.
   * Nested properties, nested required fields and enums are ignored for compatibility.
   */
  def withSchema(schema: ujson.Value): JSONValidator =
    new JSONValidator(Some(schema))

  /**
   * Create a JSON validator that also checks nested object properties, nested required fields and property enums.
   * Prefer this factory for new callers requiring schema validation.
   */
  def withNestedSchema(schema: ujson.Value): JSONValidator =
    new JSONValidator(Some(schema), validateNested = true)
}
