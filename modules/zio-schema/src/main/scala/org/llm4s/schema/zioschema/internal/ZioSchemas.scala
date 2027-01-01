package org.llm4s.schema.zioschema.internal

import org.llm4s.schema.SchemaOf
import org.llm4s.toolapi.{ ArraySchema, SchemaDefinition }
import zio.schema.Schema

import scala.util.NotGiven

/** The `SchemaOf` of a zio-schema `Schema`, built with the builders `SchemaOf`'s own derivation uses. */
private[zioschema] object ZioSchemas {

  // `SchemaOf`'s type parameter is not used when the schema is written, so the cast is confined to this method
  def schemaOf[A](schema: Schema[A]): SchemaOf[A] =
    of(schema, Shapes.nameOf(schema)).asInstanceOf[SchemaOf[A]]

  /**
   * The instance of `schema`, which an error calls `where`. The fields of a record and the cases of a sum are only
   * looked at when the JSON Schema is built, so a recursive type gets an instance, and fails there.
   */
  private def of(schema: Schema[?], where: String): SchemaOf[?] = Shapes.resolve(schema) match {
    case s: Schema.Primitive[?] =>
      Scalars.find(s.standardType).fold[SchemaOf[?]](refused(where, Shapes.unsupported(s)))(_.schemaOf)
    case s: Schema.Optional[?] =>
      if (Shapes.isOptional(s.schema)) refused(where, Shapes.NestedOption) else option(of(s.schema, where))
    case s: Schema.Sequence[?, ?, ?]         => list(of(s.elementSchema, where))
    case s: Schema.Set[?]                    => list(of(s.elementSchema, where))
    case s: Schema.NonEmptySequence[?, ?, ?] => notEmpty(list(of(s.elementSchema, where)))
    case s: Schema.Transform[?, ?, ?]        => of(s.schema, where)
    case s: Schema.Record[?]                 => record(s)
    case s: Schema.Enum[?]                   => sum(s, where)
    case _: Schema.Map[?, ?] =>
      refused(where, "a Map has no fixed set of properties, which a closed object schema needs: use a list of records")
    case _: Schema.Either[?, ?] => refused(where, "an Either has no discriminator: use a sealed trait")
    case _: Schema.Tuple2[?, ?] => refused(where, "a tuple is an array of mixed types: use a case class")
    case s                      => refused(where, Shapes.unsupported(s))
  }

  private def option[A](item: SchemaOf[A]): SchemaOf[?] =
    SchemaOf.option[A](using item, summon[NotGiven[A <:< Option[?]]])

  private def list[A](item: SchemaOf[A]): SchemaOf[?] = SchemaOf.list[A](using item)

  private def record(schema: Schema.Record[?]): SchemaOf[?] = {
    val name   = schema.id.name
    val fields = schema.nonTransientFields.toList
    SchemaOf.product[Any](
      name,
      Shapes.descriptionOf(schema.annotations),
      fields.map(_.fieldName),
      // passed by name: see `of`
      fields.map(field => validated(field, s"$name.${field.fieldName}")),
      fields.map(field => Shapes.descriptionOf(field.annotations)),
      fields.map(_ => None)
    )
  }

  private def sum(schema: Schema.Enum[?], where: String): SchemaOf[?] = Shapes.sum(schema) match {
    case Left(reason) => refused(where, reason)
    case Right(sum) =>
      val name      = schema.id.name
      val described = Shapes.descriptionOf(schema.annotations)
      val tags      = sum.cases.map(_.tag)
      if (sum.cases.forall(_.content.isLeft)) SchemaOf.enumeration[Any](name, described, tags)
      else
        SchemaOf.union[Any](
          name,
          described,
          sum.discriminator,
          sum.cases.map(_.label),
          sum.cases.map(_.content.toOption.map(record)),
          tags,
          sum.cases.map(_.description)
        )
  }

  private def validated(field: Schema.Field[?, ?], where: String): SchemaOf[?] = {
    val base = of(field.schema, where)
    Bounds.of(field.validation.bool) match {
      case Right(Bounds.Unbounded) => base
      case Right(bounds)           => bounded(base, bounds, where)
      case Left(reason)            => refused(where, reason)
    }
  }

  private def bounded[A](base: SchemaOf[A], bounds: Bounds, where: String): SchemaOf[A] = new SchemaOf[A] {
    def typeName: String                         = base.typeName
    override def typeDescription: Option[String] = base.typeDescription
    override def isOptional: Boolean             = base.isOptional
    def schema(d: String): SchemaDefinition[A] =
      bounds
        .writtenInto(base.schema(d))
        .fold(reason => refuse(where, reason), _.asInstanceOf[SchemaDefinition[A]])
  }

  /** `base`, an array, of at least one element. */
  private def notEmpty[A](base: SchemaOf[A]): SchemaOf[A] = new SchemaOf[A] {
    def typeName: String = base.typeName
    def schema(d: String): SchemaDefinition[A] = base.schema(d) match {
      case array: ArraySchema[?] => array.withMinItems(Some(1)).asInstanceOf[SchemaDefinition[A]]
      case other                 => other
    }
    // not `schema(d).toJsonSchema`, which cannot express an array of a sum type
    override def jsonSchema(d: String, strict: Boolean): ujson.Value = {
      val array = ujson.Obj.from(base.jsonSchema(d, strict).obj)
      array("minItems") = ujson.Num(1)
      array
    }
  }

  private def refused(where: String, reason: String): SchemaOf[Any] = new SchemaOf[Any] {
    def typeName: String                         = where
    def schema(d: String): SchemaDefinition[Any] = refuse(where, reason)
  }

  // As `SchemaOf` does for a recursive type: the callers that build a schema turn this into a `Left`
  private def refuse(where: String, reason: String): Nothing =
    throw new IllegalStateException(s"$where cannot be described to the model: $reason")
}
