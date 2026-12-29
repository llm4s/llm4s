package org.llm4s.schema

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import upickle.default.{ read, write, ReadWriter }

/**
 * Where the cases of a sealed trait are declared decides the tag uPickle writes and reads, so the schema must ask the
 * model for that same tag, wherever the cases are. As in [[SumRoundTripSpec]], checked against uPickle in both
 * directions.
 */
class SealedLayoutSpec extends AnyFlatSpec with Matchers {

  /** The tag of each alternative (or the values of a plain string enum), in order. */
  private def tags[A: SchemaOf]: List[String] = {
    def values(schema: ujson.Value): List[String] = schema("enum").arr.toList.map(_.str)
    val schema                                    = SchemaOf[A].toJsonSchema()
    schema.obj.get("anyOf") match {
      case Some(cases) =>
        cases.arr.toList.flatMap(c => values(c.obj.get("properties").fold(c)(_("$type"))))
      case None => values(schema)
    }
  }

  /** The tag uPickle writes for a value. */
  private def written[A: ReadWriter](value: A): String = ujson.read(write(value)) match {
    case ujson.Str(tag) => tag
    case fields         => fields("$type").str
  }

  private def agree[A: SchemaOf: ReadWriter](values: A*): Unit = {
    tags[A] shouldBe values.toList.map(written(_))
    val schema = SchemaOf[A].toJsonSchema()
    values.foreach(value => JsonSchemaValidator.validate(schema, ujson.read(write(value))) shouldBe Nil)
    // what a model that follows the schema answers is read back
    SchemaSamples.of(schema).foreach { sample =>
      withClue(s"${ujson.write(sample)}: ")(ujson.read(write(read[A](sample))) shouldBe sample)
    }
  }

  "A sealed trait with a case beside it and one in its companion" should "ask for the tags uPickle reads" in {
    agree[Outline](Outline.Round(1), Boxed(2))
    tags[Outline] shouldBe List("Outline.Round", "Boxed")
  }

  "Cases grouped in objects" should "be told apart, each with its own description" in {
    agree[Notice](
      Notice.Order.Placed("o1"),
      Notice.Order.Failed("o2"),
      Notice.Payment.Failed("declined"),
      Notice.Payment.Refunded(5),
      Notice.Payment.Pending
    )
    tags[Notice] shouldBe List("Order.Placed", "Order.Failed", "Payment.Failed", "refund", "Payment.Pending")
    SchemaOf[Notice].toJsonSchema()("anyOf").arr.toList.map(_("description").str) shouldBe
      List("An order was placed", "An order failed", "A payment failed", "Refunded", "Pending")
  }

  "Singletons declared in different places" should "ask for the strings uPickle reads" in {
    agree[Grade](Grade.Low, High)
    tags[Grade] shouldBe List("Grade.Low", "High")
  }

  "A case of two sealed traits" should "have the tag uPickle gives it" in {
    agree[Readable](Media.Book(300), Media.Page(7))
    tags[Readable] shouldBe List("Media.Book", "Page")
  }

  "Cases declared in one place" should "keep their names as tags" in {
    agree[Step](Step.Walk(10), Step.Rest)
    tags[Step] shouldBe List("Walk", "Rest")
    agree[Single](Single.Only(1))
    tags[Single] shouldBe List("Only")
  }

  "The schema as core's model" should "ask for the same tags" in {
    SchemaOf[Notice].definition.toJsonSchema(true) shouldBe SchemaOf[Notice].toJsonSchema()
    SchemaOf[Grade].definition.toJsonSchema(true) shouldBe SchemaOf[Grade].toJsonSchema()
  }
}
