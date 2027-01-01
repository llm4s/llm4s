package org.llm4s.schema.zioschema

import org.llm4s.schema.SchemaOf
import org.llm4s.schema.zioschema.internal.{ ZioReadWriters, ZioSchemas }
import upickle.default.ReadWriter
import zio.schema.Schema

/**
 * The JSON Schema of a type that has a `zio.schema.Schema`, so that it needs no second description for structured
 * output and typed tools.
 *
 * {{{
 * import org.llm4s.schema.*
 * import org.llm4s.schema.zioschema.given
 * import zio.schema.{ DeriveSchema, Schema }
 * import zio.schema.annotation.{ description, validate }
 * import zio.schema.validation.Validation
 *
 * case class Review(
 *   @description("Short headline") title: String,
 *   @description("Stars") @validate(Validation.between(1, 5)) rating: Int
 * )
 * object Review { given Schema[Review] = DeriveSchema.gen }
 *
 * client.completeStructuredOf[Review](conversation)
 * }}}
 *
 * A record, an enum, an option, a collection and a scalar get the schema `SchemaOf` derives for the same type. Of
 * zio-schema's annotations, `description`, `fieldName`, `caseName`, `discriminatorName`, `transientField` and
 * `transientCase` are read; a description that came from Scaladoc loses its comment markers. A transformed type is
 * described as the type it is written as, and a `java.time` date, time or duration as ISO-8601 text.
 *
 * A field's `validate` is written as `minimum`, `maximum`, `exclusiveMinimum`, `exclusiveMaximum`, `minLength`,
 * `maxLength` and `pattern`.
 *
 * What the model cannot be told is refused, naming the type or the field: a `Map`, an `Either`, a tuple, an `Option`
 * directly inside an `Option`, a recursive type, a sealed hierarchy nested in another, a sum without a discriminator or
 * with a field of the discriminator's name, a validation that JSON Schema has no keyword for, and `caseName` on a case of a Scala 3 `enum` (zio-schema 1.6.6 gives each plain case the annotations of
 * all of them; use a sealed trait). A `Schema` is a value, so this happens when the JSON Schema is built and not at
 * compile time: `completeStructuredOf` and `Tool.of` return a `Left`, and `toJsonSchema` throws an
 * `IllegalStateException`.
 *
 * @tparam A the described type
 */
given zioSchemaOf[A](using schema: Schema[A]): SchemaOf[A] = ZioSchemas.schemaOf(schema)

/**
 * The uPickle `ReadWriter` of a type that has a `zio.schema.Schema`: the JSON uPickle's derived `ReadWriter` reads and
 * writes for the same type, which is the JSON [[zioSchemaOf]] describes. It is not the JSON of zio-schema's own
 * `JsonCodec`, which writes a sum type and a decimal differently. An `Option` field that is missing is read as `None`,
 * as an element of a named tuple is; a derived `ReadWriter` needs a default for that. Two things a derived one lets
 * through are refused: `null` for a value that is not an `Option`, and a number that its whole-number type cannot hold.
 *
 * A field's `validate` is checked when the field is read. A value that breaks it fails to read, so `completeStructured`,
 * `completeStructuredOf` and `Tool.of` return a `Left` naming the field and the bound.
 */
given zioReadWriter[A](using schema: Schema[A]): ReadWriter[A] = ZioReadWriters.readWriter(schema)
