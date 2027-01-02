package org.llm4s.schema.zioschema.internal

import org.llm4s.schema.SchemaOf
import org.llm4s.toolapi.{ Schema as CoreSchema, SchemaDefinition }
import upickle.default.{ readwriter, ReadWriter, SimpleReader }
import zio.schema.StandardType

import java.time.*
import scala.util.Try

/** How a zio-schema standard type is described, read and written. */
final private[zioschema] case class Scalar(schemaOf: SchemaOf[?], readWriter: ReadWriter[?])

private[zioschema] object Scalars {

  def find(standardType: StandardType[?]): Option[Scalar] = all.get(standardType)

  private val all: Map[StandardType[?], Scalar] = Map(
    StandardType.StringType -> derived[String],
    StandardType.BoolType   -> derived[Boolean],
    StandardType.IntType    -> Scalar(SchemaOf[Int], exact[Int](Int.MinValue, Int.MaxValue, _.toInt)),
    StandardType.LongType   -> Scalar(SchemaOf[Long], exact[Long](Long.MinValue, Long.MaxValue, identity)),
    StandardType.DoubleType -> derived[Double],
    StandardType.FloatType  -> derived[Float],
    StandardType.UUIDType   -> derived[java.util.UUID],
    StandardType.ShortType -> Scalar(
      ranged(Short.MinValue, Short.MaxValue),
      exact[Short](Short.MinValue, Short.MaxValue, _.toShort)
    ),
    StandardType.ByteType -> Scalar(
      ranged(Byte.MinValue, Byte.MaxValue),
      exact[Byte](Byte.MinValue, Byte.MaxValue, _.toByte)
    ),
    StandardType.BigDecimalType -> Scalar(
      SchemaOf[BigDecimal],
      readwriter[BigDecimal].bimap[java.math.BigDecimal](BigDecimal(_), _.bigDecimal)
    ),
    StandardType.BigIntegerType -> Scalar(
      SchemaOf[BigInt],
      readwriter[BigInt].bimap[java.math.BigInteger](BigInt(_), _.bigInteger)
    ),
    StandardType.LocalDateType -> iso[LocalDate]("date", "2027-01-31", LocalDate.parse(_)),
    StandardType.LocalTimeType -> iso[LocalTime]("time", "10:15:30", LocalTime.parse(_)),
    StandardType.LocalDateTimeType -> iso[LocalDateTime](
      "date and time",
      "2027-01-31T10:15:30",
      LocalDateTime.parse(_)
    ),
    StandardType.InstantType -> iso[Instant]("instant in UTC", "2027-01-31T10:15:30Z", Instant.parse(_)),
    StandardType.OffsetDateTimeType -> iso[OffsetDateTime](
      "date and time",
      "2027-01-31T10:15:30+01:00",
      OffsetDateTime.parse(_)
    ),
    StandardType.ZonedDateTimeType ->
      iso[ZonedDateTime]("date and time", "2027-01-31T10:15:30+01:00[Europe/Paris]", ZonedDateTime.parse(_)),
    StandardType.DurationType -> iso[Duration]("duration", "PT1H30M", Duration.parse(_))
  )

  private def derived[A](using schemaOf: SchemaOf[A], readWriter: ReadWriter[A]): Scalar = Scalar(schemaOf, readWriter)

  private def ranged[A](min: Int, max: Int): SchemaOf[A] = new SchemaOf[A] {
    def typeName: String = "integer"
    // `SchemaDefinition`'s type parameter is not used when the schema is written: see `SchemaOf`
    def schema(d: String): SchemaDefinition[A] =
      CoreSchema.integer(d).withMinimum(min).withMaximum(max).asInstanceOf[SchemaDefinition[A]]
  }

  /**
   * uPickle's `ReadWriter` of a whole number, which refuses what its type cannot hold. uPickle's own reader cuts off a
   * fraction and wraps a number that is too large, which could bring it back inside a field's validation.
   */
  private def exact[A](min: Long, max: Long, convert: Long => A)(using readWriter: ReadWriter[A]): ReadWriter[A] = {
    val reader = new SimpleReader[A] {
      def expectedMsg: String = s"expected a whole number from $min to $max"

      private def read(number: => java.math.BigDecimal): A =
        Try(number.longValueExact).toOption
          .filter(n => n >= min && n <= max)
          .fold(throw upickle.core.Abort(expectedMsg))(convert)

      override def visitInt32(n: Int, index: Int): A      = read(java.math.BigDecimal.valueOf(n.toLong))
      override def visitInt64(n: Long, index: Int): A     = read(java.math.BigDecimal.valueOf(n))
      override def visitFloat64(n: Double, index: Int): A = read(new java.math.BigDecimal(n))
      override def visitFloat64StringParts(s: CharSequence, decIndex: Int, expIndex: Int, index: Int): A =
        visitString(s, index)
      // how uPickle writes a Long beyond 2^53
      override def visitString(s: CharSequence, index: Int): A = read(new java.math.BigDecimal(s.toString))
    }
    ReadWriter.join(using reader, readWriter)
  }

  private def iso[A](name: String, example: String, parse: CharSequence => A): Scalar = {
    val text = s"$name as ISO-8601 text, such as $example"
    Scalar(
      SchemaOf.string[A](text),
      readwriter[String].bimap[A](
        _.toString,
        s => Try(parse(s)).getOrElse(throw upickle.core.Abort(s"expected a $text, got $s"))
      )
    )
  }
}
