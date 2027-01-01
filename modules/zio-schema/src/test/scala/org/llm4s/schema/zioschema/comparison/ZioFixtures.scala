package org.llm4s.schema.zioschema.comparison

import org.llm4s.schema.SchemaOf
import upickle.default.ReadWriter
import zio.schema.{ DeriveSchema, Schema }
import zio.schema.annotation.{
  caseName,
  description,
  discriminatorName,
  fieldName,
  noDiscriminator,
  rejectExtraFields,
  transientCase,
  transientField,
  validate
}
import zio.schema.validation.{ Regex, Validation }

/**
 * Types described three ways: by `SchemaOf` and uPickle's `ReadWriter`, derived, and by a zio-schema `Schema`. The
 * module's answer for the last must be what the first two give.
 *
 * In a package of its own, because in `org.llm4s.schema.zioschema` the module's givens are in scope and are found before
 * the derived instances: each comparison would be of the module with itself.
 */
object ZioFixtures {

  final case class Address(street: String, city: String, postcode: Option[String]) derives SchemaOf, ReadWriter
  object Address { given Schema[Address] = DeriveSchema.gen }

  enum Priority derives SchemaOf, ReadWriter {
    case Low, Normal, High
  }
  object Priority { given Schema[Priority] = DeriveSchema.gen }

  sealed trait Payment derives SchemaOf, ReadWriter
  object Payment {
    final case class Card(number: String, expires: Option[String]) extends Payment
    final case class Transfer(iban: String, fee: Double)           extends Payment
    case object Cash                                               extends Payment
    given Schema[Payment] = DeriveSchema.gen
  }

  enum Shape derives SchemaOf, ReadWriter {
    case Circle(radius: Double)
    case Box(width: Double, height: Double)
    case Point
  }
  object Shape { given Schema[Shape] = DeriveSchema.gen }

  final case class Line(sku: String, quantity: Int, notes: List[String]) derives SchemaOf, ReadWriter
  object Line { given Schema[Line] = DeriveSchema.gen }

  final case class Order(
    id: Long,
    customer: String,
    address: Address,
    billing: Option[Address],
    priority: Priority,
    payment: Payment,
    lines: List[Line],
    tags: Set[String],
    paid: Boolean
  ) derives SchemaOf,
        ReadWriter
  object Order { given Schema[Order] = DeriveSchema.gen }

  final case class Scalars(
    text: String,
    int: Int,
    long: Long,
    double: Double,
    float: Float,
    flag: Boolean,
    decimal: BigDecimal,
    whole: BigInt,
    id: java.util.UUID
  ) derives SchemaOf,
        ReadWriter
  object Scalars { given Schema[Scalars] = DeriveSchema.gen }

  final case class Collections(
    list: List[Int],
    vector: Vector[Address],
    set: Set[String],
    nested: List[List[String]],
    shapes: List[Shape]
  ) derives SchemaOf,
        ReadWriter
  object Collections { given Schema[Collections] = DeriveSchema.gen }

  final case class Defaults(name: String, retries: Int = 3, label: Option[String] = Some("none"))
      derives SchemaOf,
        ReadWriter
  object Defaults { given Schema[Defaults] = DeriveSchema.gen }

  // More fields than zio-schema's `CaseClass22`, so its `Schema` is a transformed `GenericRecord`
  final case class Wide(
    f01: Int,
    f02: Int,
    f03: Int,
    f04: Int,
    f05: Int,
    f06: Int,
    f07: Int,
    f08: Int,
    f09: Int,
    f10: Int,
    f11: Int,
    f12: Int,
    f13: Int,
    f14: Int,
    f15: Int,
    f16: Int,
    f17: Int,
    f18: Int,
    f19: Int,
    f20: Int,
    f21: Int,
    f22: Int,
    f23: Option[String]
  ) derives SchemaOf,
        ReadWriter
  object Wide { given Schema[Wide] = DeriveSchema.gen }

  // ---- The same type annotated for each library: the two schemas must be equal

  @org.llm4s.schema.description("A product review")
  @description("A product review")
  final case class Review(
    @org.llm4s.schema.description("Short headline") @description("Short headline") title: String,
    @org.llm4s.schema.description("Stars") @upickle.implicits.key("star_rating")
    @description("Stars") @fieldName("star_rating") rating: Int
  ) derives SchemaOf,
        ReadWriter
  object Review { given Schema[Review] = DeriveSchema.gen }

  @org.llm4s.schema.description("What happened")
  @description("What happened")
  @upickle.implicits.key("kind")
  @discriminatorName("kind")
  sealed trait Event derives SchemaOf, ReadWriter
  object Event {
    @org.llm4s.schema.description("Somebody signed up")
    @description("Somebody signed up")
    @upickle.implicits.key("signed_up")
    @caseName("signed_up")
    final case class SignedUp(name: String) extends Event
    @upickle.implicits.key("closed")
    @caseName("closed")
    case object Closed extends Event
    given Schema[Event] = DeriveSchema.gen
  }

  // ---- Described by zio-schema alone

  final case class Booking(
    @validate(Validation.minLength(1) && Validation.maxLength(40)) guest: String,
    @validate(Validation.between(1, 14)) nights: Int,
    @validate(Validation.greaterThan(0.0)) price: Double,
    @validate(Validation.regex(Regex.letter.exactly(3))) currency: String,
    @validate(Validation.greaterThan(0L)) reference: Long,
    @validate(!Validation.lessThan(18)) age: Int,
    @validate(Validation.lessThan(5).optional()) children: Option[Int]
  )
  object Booking { given Schema[Booking] = DeriveSchema.gen }

  final case class Confirmation(id: String)
  object Confirmation { given Schema[Confirmation] = DeriveSchema.gen }

  final case class Email(value: String)
  object Email {
    given Schema[Email] = Schema[String].transformOrFail(
      text => if (text.contains("@")) Right(Email(text)) else Left(s"$text is not an e-mail address"),
      email => Right(email.value)
    )
  }
  final case class Contact(email: Email, backup: Option[Email])
  object Contact { given Schema[Contact] = DeriveSchema.gen }

  final case class Dates(day: java.time.LocalDate, at: java.time.Instant, lasts: java.time.Duration)
  object Dates { given Schema[Dates] = DeriveSchema.gen }

  final case class Small(short: Short, byte: Byte, @validate(Validation.greaterThan(0.toShort)) positive: Short)
  object Small { given Schema[Small] = DeriveSchema.gen }

  final case class Session(user: String, @transientField token: String = "secret")
  object Session { given Schema[Session] = DeriveSchema.gen }

  @rejectExtraFields
  final case class Closed(name: String)
  object Closed { given Schema[Closed] = DeriveSchema.gen }

  sealed trait Visible
  object Visible {
    final case class Shown(name: String) extends Visible
    @transientCase
    final case class Hidden(name: String) extends Visible
    given Schema[Visible] = DeriveSchema.gen
  }

  sealed trait Command
  object Command {
    @rejectExtraFields
    final case class Stop(reason: String) extends Command
    final case class Go(to: String)       extends Command
    given Schema[Command] = DeriveSchema.gen
  }

  final case class Group(members: zio.NonEmptyChunk[String])
  object Group { given Schema[Group] = DeriveSchema.gen }

  // ---- Shapes the model cannot be told about

  final case class Node(value: Int, children: List[Node])
  object Node { given Schema[Node] = DeriveSchema.gen }

  final case class WithMap(scores: Map[String, Int])
  object WithMap { given Schema[WithMap] = DeriveSchema.gen }

  final case class WithEither(result: Either[String, Int])
  object WithEither { given Schema[WithEither] = DeriveSchema.gen }

  final case class WithTuple(pair: (String, Int))
  object WithTuple {
    given Schema[WithTuple] = Schema.CaseClass1[(String, Int), WithTuple](
      zio.schema.TypeId.parse("example.WithTuple"),
      Schema
        .Field("pair", Schema.Tuple2(Schema[String], Schema[Int]), get0 = _.pair, set0 = (w, p) => w.copy(pair = p)),
      WithTuple(_)
    )
  }

  final case class NestedOption(value: Option[Option[Int]])
  object NestedOption { given Schema[NestedOption] = DeriveSchema.gen }

  final case class WithZone(zone: java.time.ZoneId)
  object WithZone { given Schema[WithZone] = DeriveSchema.gen }

  final case class DecimalBound(@validate(Validation.greaterThan(BigDecimal(0))) total: BigDecimal)
  object DecimalBound { given Schema[DecimalBound] = DeriveSchema.gen }

  final case class EitherLength(@validate(Validation.minLength(5) || Validation.maxLength(1)) code: String)
  object EitherLength { given Schema[EitherLength] = DeriveSchema.gen }

  final case class TwoPatterns(
    @validate(Validation.regex(Regex.letter.atLeast(1)) && Validation.regex(Regex.digit.atLeast(1))) code: String
  )
  object TwoPatterns { given Schema[TwoPatterns] = DeriveSchema.gen }

  @noDiscriminator
  sealed trait Untagged
  object Untagged {
    final case class Number(value: Int)  extends Untagged
    final case class Text(value: String) extends Untagged
    given Schema[Untagged] = DeriveSchema.gen
  }

  sealed trait Animal
  object Animal {
    sealed trait Pet extends Animal
    object Pet {
      final case class Dog(name: String) extends Pet
      final case class Cat(name: String) extends Pet
    }
    final case class Wild(habitat: String) extends Animal
    given Schema[Animal] = DeriveSchema.gen
  }

  @discriminatorName("type")
  sealed trait Clash
  object Clash {
    final case class Shop(`type`: String) extends Clash
    final case class Home(town: String)   extends Clash
    given Schema[Clash] = DeriveSchema.gen
  }

  // zio-schema 1.6.6 gives each singleton case of a Scala 3 `enum` the annotations of all of its cases
  enum Renamed {
    @caseName("first") case One
    case Two
  }
  object Renamed { given Schema[Renamed] = DeriveSchema.gen }
}
