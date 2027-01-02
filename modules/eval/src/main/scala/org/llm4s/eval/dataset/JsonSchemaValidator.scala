package org.llm4s.eval.dataset

import scala.collection.mutable.ListBuffer

/**
 * Lightweight structural validator for JSON values against a JSON Schema subset.
 *
 * Only the following schema keywords are recognised; all others are silently ignored:
 *  - `type`                 — checks the JSON type of the value (`object`, `array`, `string`,
 *                             `number`, `integer`, `boolean`, `null`), or any of an array of them; unknown
 *                             type strings are skipped
 *  - `enum`                 — verifies that the value equals one of the listed entries, by JSON equality; a non-array
 *                             `enum` is ignored
 *  - `anyOf`                — verifies that the value passes validation against at least one schema in the array;
 *                             a non-array `anyOf` is ignored
 *  - `items`                — when the value is a JSON array, validates each element against it
 *  - `required`             — when the value is a JSON object, verifies that each named key is present
 *  - `properties`           — when the value is a JSON object, recursively validates each listed
 *                             property against its sub-schema
 *  - `additionalProperties` — when the value is a JSON object and `additionalProperties` is `false`, rejects keys not
 *                             listed in `properties`; when it is a schema object, validates each unlisted key against it
 *
 * This is intentionally '''not''' a full JSON Schema implementation (no `if/then/else`,
 * `$ref`, `allOf`, `oneOf`, etc.). It is sufficient for validating the structure of
 * [[Example]] inputs and outputs in evaluation datasets and derived schemas.
 */
object JsonSchemaValidator {

  private val SupportedTypes = Set("object", "array", "string", "number", "integer", "boolean", "null")

  /**
   * Validates `value` against `schema`, collecting all errors before returning.
   *
   * @param value  the JSON value to validate
   * @param schema a `ujson.Obj` JSON Schema fragment; non-object schemas are accepted as-is
   * @return `Right(())` if validation passes, `Left(errors)` with one message per violation
   */
  def validate(value: ujson.Value, schema: ujson.Value): Either[List[String], Unit] = {
    val errors = ListBuffer.empty[String]
    validateInternal(value, schema, errors, "")
    val errorList = errors.result()
    if (errorList.isEmpty) Right(()) else Left(errorList)
  }

  private def validateInternal(
    value: ujson.Value,
    schema: ujson.Value,
    errors: ListBuffer[String],
    path: String
  ): Unit =
    schema.objOpt.foreach { schemaObj =>
      checkType(value, schemaObj, errors, path)
      checkEnum(value, schemaObj, errors, path)
      checkAnyOf(value, schemaObj, errors, path)
      checkRequired(value, schemaObj, errors, path)
      checkProperties(value, schemaObj, errors, path)
      checkAdditionalProperties(value, schemaObj, errors, path)
      checkItems(value, schemaObj, errors, path)
    }

  private def checkAnyOf(
    value: ujson.Value,
    schemaObj: ujson.Obj,
    errors: ListBuffer[String],
    path: String
  ): Unit =
    schemaObj.value.get("anyOf").flatMap(_.arrOpt).foreach { alternatives =>
      if (!alternatives.exists(sub => validate(value, sub).isRight)) {
        val pathStr = if (path.isEmpty) "" else s"$path: "
        errors += s"${pathStr}Value ${ujson.write(value)} did not match any schema in anyOf"
      }
    }

  private def checkItems(
    value: ujson.Value,
    schemaObj: ujson.Obj,
    errors: ListBuffer[String],
    path: String
  ): Unit =
    for {
      arr        <- value.arrOpt
      itemSchema <- schemaObj.value.get("items")
    } arr.zipWithIndex.foreach { case (element, i) => validateInternal(element, itemSchema, errors, s"$path[$i]") }

  private def checkType(
    value: ujson.Value,
    schemaObj: ujson.Obj,
    errors: ListBuffer[String],
    path: String
  ): Unit =
    schemaObj.value.get("type").foreach { typeValue =>
      // a type name, or an array of them that the value must match one of (#3020)
      val names =
        typeValue.strOpt.map(Seq(_)).getOrElse(typeValue.arrOpt.map(_.value.flatMap(_.strOpt).toSeq).getOrElse(Nil))
      val known = names.filter(SupportedTypes.contains)
      if (known.nonEmpty && !known.exists(typeMatches(value, _))) {
        val pathStr = if (path.isEmpty) "" else s"$path: "
        errors += s"${pathStr}Expected type '${known.mkString("' or '")}' but got '${jsonTypeName(value)}'"
      }
    }

  private def checkEnum(
    value: ujson.Value,
    schemaObj: ujson.Obj,
    errors: ListBuffer[String],
    path: String
  ): Unit =
    schemaObj.value.get("enum").flatMap(_.arrOpt).foreach { allowed =>
      if (!allowed.contains(value)) {
        val pathStr = if (path.isEmpty) "" else s"$path: "
        errors += s"${pathStr}Value ${ujson.write(value)} is not one of ${ujson.write(ujson.Arr.from(allowed))}"
      }
    }

  private def checkRequired(
    value: ujson.Value,
    schemaObj: ujson.Obj,
    errors: ListBuffer[String],
    path: String
  ): Unit =
    value.objOpt.foreach { valueObj =>
      schemaObj.value.get("required").foreach { requiredValue =>
        requiredValue.arrOpt.foreach { requiredArr =>
          requiredArr.value.foreach { key =>
            key.strOpt.foreach { keyStr =>
              if (!valueObj.value.contains(keyStr)) {
                val pathStr = if (path.isEmpty) "" else s"$path: "
                errors += s"${pathStr}Missing required field: $keyStr"
              }
            }
          }
        }
      }
    }

  private def checkProperties(
    value: ujson.Value,
    schemaObj: ujson.Obj,
    errors: ListBuffer[String],
    path: String
  ): Unit =
    value.objOpt.foreach { valueObj =>
      schemaObj.value.get("properties").foreach { propsValue =>
        propsValue.objOpt.foreach { propsObj =>
          propsObj.value.foreach { case (key, subSchema) =>
            valueObj.value.get(key).foreach { propertyValue =>
              val newPath = if (path.isEmpty) key else s"$path.$key"
              validateInternal(propertyValue, subSchema, errors, newPath)
            }
          }
        }
      }
    }

  private def checkAdditionalProperties(
    value: ujson.Value,
    schemaObj: ujson.Obj,
    errors: ListBuffer[String],
    path: String
  ): Unit =
    value.objOpt.foreach { valueObj =>
      schemaObj.value.get("additionalProperties").foreach {
        case ujson.Bool(false) =>
          val declared = schemaObj.value.get("properties").flatMap(_.objOpt).map(_.value.keySet).getOrElse(Set.empty)
          valueObj.value.keys.filterNot(declared.contains).foreach { extraKey =>
            val pathStr = if (path.isEmpty) "" else s"$path: "
            errors += s"${pathStr}Unexpected additional property: $extraKey"
          }
        case subSchema: ujson.Obj =>
          val declared = schemaObj.value.get("properties").flatMap(_.objOpt).map(_.value.keySet).getOrElse(Set.empty)
          valueObj.value.foreach { case (key, propertyValue) =>
            if (!declared.contains(key)) {
              val newPath = if (path.isEmpty) key else s"$path.$key"
              validateInternal(propertyValue, subSchema, errors, newPath)
            }
          }
        case _ => ()
      }
    }

  private def typeMatches(value: ujson.Value, typeName: String): Boolean =
    typeName match {
      case "object"  => value match { case _: ujson.Obj => true; case _ => false }
      case "array"   => value match { case _: ujson.Arr => true; case _ => false }
      case "string"  => value match { case _: ujson.Str => true; case _ => false }
      case "number"  => value match { case _: ujson.Num => true; case _ => false }
      case "integer" => value match { case ujson.Num(n) => n.isWhole; case _ => false }
      case "boolean" => value match { case _: ujson.Bool => true; case _ => false }
      case "null"    => value.isNull
      case _         => true
    }

  private def jsonTypeName(value: ujson.Value): String = value match {
    case _: ujson.Obj  => "object"
    case _: ujson.Arr  => "array"
    case _: ujson.Str  => "string"
    case _: ujson.Num  => "number"
    case _: ujson.Bool => "boolean"
    case ujson.Null    => "null"
  }
}
