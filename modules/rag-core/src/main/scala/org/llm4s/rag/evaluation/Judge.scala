package org.llm4s.rag.evaluation

import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.{ JsonReply, LLMClient }
import org.llm4s.llmconnect.model.{ Completion, CompletionOptions, Conversation, ResponseFormat }
import org.llm4s.types.Result
import org.llm4s.util.BoundedJson

import scala.util.Try

/**
 * How a RAGAS metric asks its judge and reads the reply (#3018).
 *
 * Each call asks for structured output: an object whose one field, `key`, is the array the prompt describes, as a
 * strict `ResponseFormat.JsonSchema`. A provider that enforces schemas returns exactly that. One that refuses the
 * format (a `ValidationError`, from the library for a model its registry says has no structured output, or from the
 * provider) is asked once more without it. Either way the reply is read leniently: the object's array, a bare array,
 * or the first `[...]` in prose or a Markdown fence, found by `JsonReply`.
 */
private[evaluation] object Judge {

  /** `{ key: [string] }`. */
  def strings(key: String, description: String): Shape =
    Shape(key, ujson.Obj("type" -> "string", "description" -> description))

  /**
   * `{ key: [{ field: type, ... }] }`, every field required, as strict mode wants; a type `"integer|null"` is the
   * union of the two.
   */
  def objects(key: String, fields: (String, String)*): Shape =
    Shape(
      key,
      ujson.Obj(
        "type"                 -> "object",
        "properties"           -> ujson.Obj.from(fields.map((name, tpe) => name -> ujson.Obj("type" -> typeOf(tpe)))),
        "required"             -> ujson.Arr.from(fields.map(f => ujson.Str(f._1))),
        "additionalProperties" -> false
      )
    )

  private def typeOf(tpe: String): ujson.Value = tpe.split('|').toSeq match {
    case Seq(one) => ujson.Str(one)
    case many     => ujson.Arr.from(many.map(ujson.Str(_)))
  }

  /** The reply's array under `key`, and the schema that asks for it. */
  final case class Shape(key: String, item: ujson.Value) {
    def schema: ujson.Value = ujson.Obj(
      "type"                 -> "object",
      "properties"           -> ujson.Obj(key -> ujson.Obj("type" -> "array", "items" -> item)),
      "required"             -> ujson.Arr(key),
      "additionalProperties" -> false
    )
    def format: ResponseFormat = ResponseFormat.JsonSchema(schema, name = s"ragas_$key", strict = true)
  }

  /** The judge's reply to `conversation`, asked for as `shape`; without the format if the client refuses it. */
  def complete(
    client: LLMClient,
    conversation: Conversation,
    options: CompletionOptions,
    shape: Shape
  ): Result[Completion] =
    client.complete(conversation, options.withResponseFormat(shape.format)) match {
      case Left(_: ValidationError) => client.complete(conversation, options.withResponseFormat(None))
      case other                    => other
    }

  /**
   * The array in a judge's reply: the field `key` of a JSON object, a bare JSON array, or the first `[...]` in the
   * text. The text is the model's: a document nested more than 512 levels deep is refused before it is parsed, since
   * a value that deep overflows the stack of whatever renders it (#1562).
   */
  def readArray(response: String, key: String): Result[Seq[ujson.Value]] =
    // the JSON the reply holds, found as llm4s finds it (#2952); else the first array in it, past an object in prose
    JsonReply.parse(response).toOption.flatMap(arrayIn(_, key)) match {
      case Some(values) => Right(values)
      case None =>
        BoundedJson
          .read(JsonReply.extractOf(response, '['))
          .flatMap(json => Try(json.arr.toSeq).toEither.left.map(e => EvaluationError.parseError(e.getMessage)))
    }

  private def arrayIn(json: ujson.Value, key: String): Option[Seq[ujson.Value]] = json match {
    case ujson.Arr(values) => Some(values.toSeq)
    case ujson.Obj(fields) => fields.get(key).flatMap(_.arrOpt).map(_.toSeq)
    case _                 => None
  }
}
