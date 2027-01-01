package org.llm4s.schema.zioschema.internal

import zio.schema.Schema
import zio.schema.annotation.{ description, discriminatorName }

/** What the JSON Schema and the `ReadWriter` of a `Schema` must agree on. */
private[zioschema] object Shapes {

  /** uPickle's name for the property that holds a case's tag. */
  private val DefaultDiscriminator = "$type"

  /** One case of a sum: `value` is set for a case without fields, `record` for one that has them. */
  final case class SumCase(
    tag: String,
    label: String,
    description: Option[String],
    content: Either[Any, Schema.Record[Any]],
    holds: Any => Boolean
  )

  final case class Sum(discriminator: String, cases: List[SumCase])

  /** The cases of `schema` that are read and written, or why it cannot be. */
  def sum(schema: Schema.Enum[?]): Either[String, Sum] = {
    val cases = schema.nonTransientCases.toList
    if (schema.noDiscriminator)
      Left("a sum type without a discriminator cannot be read back: remove @noDiscriminator, or use a sealed trait")
    else if (cases.isEmpty) Left("it has no case that is read or written")
    else {
      val read = cases.map(sumCase)
      read.collectFirst { case Left(reason) => Left(reason) }.getOrElse {
        val discriminator =
          schema.annotations.collectFirst { case discriminatorName(name) => name }.getOrElse(DefaultDiscriminator)
        val sum = Sum(discriminator, read.collect { case Right(c) => c })
        sum.cases
          .find(_.content.exists(_.nonTransientFields.exists(_.fieldName == discriminator)))
          .map(c => s"its case ${c.label} has a field named $discriminator, as the discriminator is")
          .toLeft(sum)
      }
    }
  }

  private def sumCase(c: Schema.Case[?, ?]): Either[String, SumCase] = {
    val isCase    = c.isCase.asInstanceOf[Any => Boolean]
    val described = descriptionOf(c.annotations)
    resolve(c.schema) match {
      case SingleValue(value: scala.reflect.Enum) =>
        // zio-schema 1.6.6 gives a plain case of a Scala 3 `enum` the annotations of every case, so none can be told
        // to be its own.
        if (c.caseName != c.id)
          Left("@caseName on a case of a Scala 3 enum names every plain case alike: use a sealed trait")
        else Right(SumCase(c.id, c.id, None, Left(value), _ == value))
      case SingleValue(value) => Right(SumCase(c.caseName, c.id, described, Left(value), _ == value))
      case record: Schema.Record[?] =>
        Right(SumCase(c.caseName, c.id, described, Right(record.asInstanceOf[Schema.Record[Any]]), isCase))
      case _: Schema.Enum[?] =>
        Left(s"its case ${c.id} is itself a sealed hierarchy: list the cases directly under one sealed trait or enum")
      case _ => Left(s"its case ${c.id} is not a record")
    }
  }

  /** The value of a schema with one: a case object, or an enum's case without parameters, but not `Empty()`. */
  private object SingleValue {
    def unapply(schema: Schema[?]): Option[Any] = schema match {
      case record: Schema.CaseClass0[?] =>
        val value: Any = record.defaultConstruct()
        Option.when(value.asInstanceOf[AnyRef] eq record.defaultConstruct().asInstanceOf[AnyRef])(value)
      case _ => None
    }
  }

  /** `schema` itself, for one that is deferred. */
  @scala.annotation.tailrec
  def resolve(schema: Schema[?]): Schema[?] = schema match {
    case deferred: Schema.Lazy[?] => resolve(deferred.schema)
    case other                    => other
  }

  /** Whether `schema` is written as a value or `null`. */
  @scala.annotation.tailrec
  def isOptional(schema: Schema[?]): Boolean = resolve(schema) match {
    case _: Schema.Optional[?]                => true
    case transform: Schema.Transform[?, ?, ?] => isOptional(transform.schema)
    case _                                    => false
  }

  /** The first description, which is the one written as an annotation when there is Scaladoc too. */
  def descriptionOf(annotations: Iterable[Any]): Option[String] =
    annotations.collectFirst { case description(text) => withoutCommentMarkers(text) }.filter(_.nonEmpty)

  // zio-schema's derivation passes a type's Scaladoc as it stands in the source
  private def withoutCommentMarkers(text: String): String = {
    val trimmed = text.trim
    if (!trimmed.startsWith("/**")) trimmed
    else
      trimmed
        .stripPrefix("/**")
        .stripSuffix("*/")
        .linesIterator
        .map(_.trim.stripPrefix("*").trim)
        .takeWhile(!_.startsWith("@"))
        .filter(_.nonEmpty)
        .mkString(" ")
  }

  /** What an error calls a type on its own. */
  def nameOf(schema: Schema[?]): String = resolve(schema) match {
    case record: Schema.Record[?]    => record.id.name
    case sum: Schema.Enum[?]         => sum.id.name
    case scalar: Schema.Primitive[?] => scalar.standardType.tag
    case _: Schema.Map[?, ?]         => "a Map"
    case _: Schema.Either[?, ?]      => "an Either"
    case _: Schema.Tuple2[?, ?]      => "a tuple"
    case other                       => s"a ${other.getClass.getSimpleName}"
  }

  /** Why `schema`, of a shape neither side knows, is refused. */
  def unsupported(schema: Schema[?]): String = schema match {
    case failed: Schema.Fail[?] => failed.message
    case scalar: Schema.Primitive[?] =>
      s"${scalar.standardType.tag} has no JSON form here: give it one with a Schema built from one that has, such as " +
        "Schema[String].transform"
    case other => s"a ${other.getClass.getSimpleName} has no JSON form here"
  }

  val NestedOption = "an Option directly inside an Option cannot be told from None when it is written as null"
}
