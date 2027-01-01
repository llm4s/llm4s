package org.llm4s.schema.zioschema.comparison

import org.llm4s.schema.SchemaOf
import org.llm4s.schema.zioschema
import org.llm4s.schema.zioschema.comparison.ZioFixtures.*
import org.scalatest.Assertion
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.schema.Schema
import zio.schema.annotation.description

/** The JSON Schema of a `zio.schema.Schema`, against the one `SchemaOf` derives for the same type. */
class ZioSchemaOfSpec extends AnyFlatSpec with Matchers {

  /** Equal as text, so the order of the keys counts too, and as core's schema model. */
  private def sameAsDerived[A](using schema: Schema[A], derived: SchemaOf[A]): Assertion = {
    val ours = zioschema.zioSchemaOf[A]
    List(true, false).foreach { strict =>
      withClue(s"strict = $strict: ") {
        ujson.write(ours.toJsonSchema(strict), indent = 2) shouldBe ujson.write(
          derived.toJsonSchema(strict),
          indent = 2
        )
      }
    }
    ours.definition.toJsonSchema(strict = true) shouldBe derived.definition.toJsonSchema(strict = true)
  }

  private def properties[A](using Schema[A]): ujson.Value = zioschema.zioSchemaOf[A].toJsonSchema()("properties")

  private def refusal[A](using Schema[A]): String =
    intercept[IllegalStateException](zioschema.zioSchemaOf[A].toJsonSchema()).getMessage

  "zioSchemaOf" should "describe a record as SchemaOf does" in {
    sameAsDerived[Address]
  }

  it should "describe each scalar as SchemaOf does" in {
    sameAsDerived[Scalars]
  }

  it should "describe an enum of plain cases as SchemaOf does" in {
    sameAsDerived[Priority]
  }

  it should "describe a sealed trait whose cases have fields as SchemaOf does" in {
    sameAsDerived[Payment]
  }

  it should "describe an enum whose cases have fields as SchemaOf does" in {
    sameAsDerived[Shape]
  }

  it should "describe collections as SchemaOf does" in {
    sameAsDerived[Collections]
  }

  it should "describe nested records, options, enums and sums as SchemaOf does" in {
    sameAsDerived[Order]
  }

  it should "describe fields with a default as SchemaOf does" in {
    sameAsDerived[Defaults]
  }

  it should "describe a record of more than 22 fields as SchemaOf does" in {
    sameAsDerived[Wide]
  }

  it should "use zio-schema's description and field name annotations" in {
    sameAsDerived[Review]
  }

  it should "use zio-schema's case name and discriminator annotations" in {
    sameAsDerived[Event]
  }

  it should "strip the comment markers of a Scaladoc description" in {
    val documented =
      Schema[Address].annotate(description("/** Where to send it.\n  * Always in the UK.\n  * @see x\n  */"))
    zioschema.zioSchemaOf(using documented).toJsonSchema()("description") shouldBe
      ujson.Str("Where to send it. Always in the UK.")
  }

  it should "write a field's validation as bounds, lengths and a pattern" in {
    val booking = properties[Booking]
    booking("guest") shouldBe
      ujson.Obj("type" -> "string", "description" -> "guest", "minLength" -> 1, "maxLength" -> 40)
    booking("nights") shouldBe
      ujson.Obj("type" -> "integer", "description" -> "nights", "minimum" -> 1, "maximum" -> 14)
    booking("price") shouldBe ujson.Obj("type" -> "number", "description" -> "price", "exclusiveMinimum" -> 0)
    booking("currency")("pattern") shouldBe ujson.Str("^(?:([a-zA-Z]){3})$")
    // an integer's exclusive bound is written as the inclusive one it equals
    booking("reference") shouldBe ujson.Obj("type" -> "integer", "description" -> "reference", "minimum" -> 1)
    booking("age")("minimum") shouldBe ujson.Num(18)
    booking("children")("maximum") shouldBe ujson.Num(4)
  }

  it should "describe a transformed type as the type it is written as" in {
    properties[Contact]("email") shouldBe ujson.Obj("type" -> "string", "description" -> "email")
  }

  it should "describe dates and times as strings that name their format" in {
    val dates = properties[Dates]
    List("day", "at", "lasts").foreach { field =>
      dates(field)("type") shouldBe ujson.Str("string")
      dates(field)("description").str should include("ISO-8601")
    }
  }

  it should "describe a Short and a Byte as integers in their range" in {
    val small = properties[Small]
    small("short")("minimum") shouldBe ujson.Num(-32768)
    small("short")("maximum") shouldBe ujson.Num(32767)
    small("byte")("maximum") shouldBe ujson.Num(127)
    small("positive")("minimum") shouldBe ujson.Num(1)
    small("positive")("maximum") shouldBe ujson.Num(32767)
  }

  it should "ask for at least one element of a non-empty collection" in {
    properties[Group]("members")("minItems") shouldBe ujson.Num(1)
  }

  it should "leave out transient fields and cases" in {
    properties[Session].obj.keys.toList shouldBe List("user")
    zioschema.zioSchemaOf[Visible].toJsonSchema()("anyOf").arr should have size 1
  }

  it should "refuse a Map, naming the field" in {
    refusal[WithMap] should (include("WithMap.scores").and(include("Map")))
  }

  it should "refuse an Either, a tuple and an Option of an Option, naming the field" in {
    refusal[WithEither] should include("WithEither.result")
    refusal[WithTuple] should include("WithTuple.pair")
    refusal[NestedOption] should include("NestedOption.value")
  }

  it should "refuse a recursive type, naming it" in {
    refusal[Node] should include("recursive type Node")
  }

  it should "refuse a standard type with no JSON form, and say how to give it one" in {
    refusal[WithZone] should (include("WithZone.zone").and(include("transform")))
  }

  it should "refuse a validation JSON Schema cannot express, naming the field" in {
    refusal[DecimalBound] should include("DecimalBound.total")
    refusal[EitherLength] should include("EitherLength.code")
    refusal[TwoPatterns] should include("TwoPatterns.code")
  }

  it should "refuse a sum type without a discriminator" in {
    refusal[Untagged] should (include("Untagged").and(include("discriminator")))
  }

  it should "refuse a sealed hierarchy nested in another, as SchemaOf does" in {
    refusal[Animal] should (include("Animal").and(include("Pet is itself a sealed hierarchy")))
  }

  it should "refuse a case with a field of the discriminator's name, which would hide it" in {
    refusal[Clash] should (include("Clash").and(include("Shop has a field named type")))
  }

  it should "refuse @caseName on a Scala 3 enum, whose cases share their annotations" in {
    refusal[Renamed] should (include("Renamed").and(include("@caseName")))
  }

  it should "refuse a type that is not a record, an enum or a scalar on its own" in {
    refusal(using Schema.map(using Schema[String], Schema[Int])) should include("Map")
    refusal(using Schema.Dynamic()) should include("cannot be described")
    refusal(using Schema.Fail[Int]("no schema for this")) should include("no schema for this")
  }
}
