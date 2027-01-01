package org.llm4s.schema.zioschema

import scala.language.`3.7`

import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.model.{ Conversation, ResponseFormat, UserMessage }
import org.llm4s.schema.*
import org.llm4s.schema.zioschema.comparison.ZioFixtures.*
import org.llm4s.schema.zioschema.given
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }
import org.llm4s.toolapi.{ ToolCallError, ToolFunction }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.schema.{ DeriveSchema, Schema }
import zio.schema.annotation.fieldName

final case class Parcel(street: String, city: String, postcode: Option[String])
object Parcel { given Schema[Parcel] = DeriveSchema.gen }

final case class Rated(text: String, @fieldName("star_rating") stars: Int)
object Rated { given Schema[Rated] = DeriveSchema.gen }

/** `completeStructuredOf`, `streamStructuredOf` and `Tool.of` with types that only have a `zio.schema.Schema`. */
class ZioStructuredOutputSpec extends AnyFlatSpec with Matchers {

  private val conversation = Conversation(Seq(UserMessage("Book a room.")))

  private def reply(json: String): ScriptedLLMClient = ScriptedLLMClient.always(Reply.text(json))

  private val booking = Booking("Ada", 3, 99.5, "GBP", 9007199254740993L, 36, None)

  private val json =
    """{"guest":"Ada","nights":3,"price":99.5,"currency":"GBP","reference":9007199254740993,"age":36,"children":null}"""

  private val arguments = ujson.Obj(
    "guest"     -> "Ada",
    "nights"    -> 3,
    "price"     -> 99.5,
    "currency"  -> "GBP",
    "reference" -> 7,
    "age"       -> 36
  )

  private val book: ToolFunction[Confirmation] =
    Tool
      .of[Booking, Confirmation]("book", "Books a stay")(b => Right(Confirmation(s"${b.guest}-${b.nights}")))
      .fold(e => throw new IllegalStateException(e.message), identity)

  "completeStructuredOf" should "send the schema and read the reply, a Long beyond 2^53 included" in {
    val client = reply(json)
    client.completeStructuredOf[Booking](conversation) shouldBe Right(booking)
    client.lastCall.flatMap(_.options.responseFormat) match {
      case Some(format: ResponseFormat.JsonSchema) =>
        format.schema("properties")("nights")("maximum") shouldBe ujson.Num(14)
      case other => fail(s"expected a JSON Schema response format, got $other")
    }
  }

  it should "return a Left naming the field and the bound for a reply that breaks a validation" in {
    reply(json.replace("\"nights\":3", "\"nights\":30")).completeStructuredOf[Booking](conversation) match {
      case Left(e: ValidationError) =>
        e.message should include("$['nights']: 30 must be at least 1 and at most 14")
      case other => fail(s"expected a ValidationError, got $other")
    }
  }

  it should "read a sum type" in {
    reply("""{"value":{"$type":"Transfer","iban":"GB00","fee":1}}""")
      .completeStructuredOf[Payment](conversation) shouldBe Right(Payment.Transfer("GB00", 1))
  }

  it should "return a Left, without calling the model, for a type the schema cannot describe" in {
    val client = reply("{}")
    client.completeStructuredOf[WithMap](conversation) match {
      case Left(e: ValidationError) => e.message should include("WithMap.scores")
      case other                    => fail(s"expected a ValidationError, got $other")
    }
    client.completeStructuredOf[Node](conversation).isLeft shouldBe true
    client.lastCall shouldBe None
  }

  "streamStructuredOf" should "report partial values and return the finished one" in {
    val seen   = scala.collection.mutable.ListBuffer.empty[Option[String]]
    val client = reply("""{"street":"1 High Street","city":"Leeds","postcode":null}""")
    client.streamStructuredOf[Parcel](conversation)(p => seen += p.street) shouldBe
      Right(Parcel("1 High Street", "Leeds", None))
    seen.last shouldBe Some("1 High Street")
  }

  it should "give a renamed field in the finished value only" in {
    val seen = scala.collection.mutable.ListBuffer.empty[(Option[String], Option[Int])]
    reply("""{"text":"fine","star_rating":4}""")
      .streamStructuredOf[Rated](conversation)(p => seen += ((p.text, p.stars))) shouldBe Right(Rated("fine", 4))
    seen.last shouldBe ((Some("fine"), None))
  }

  "Tool.of" should "send the bounds, read the arguments and write the result" in {
    val parameters = book.toolDefinition(strict = true)("function")("parameters")
    parameters("properties")("guest")("maxLength") shouldBe ujson.Num(40)
    book.execute(arguments) shouldBe Right(ujson.Obj("id" -> "Ada-3"))
  }

  it should "refuse an argument that breaks a validation, naming it and the bound" in {
    val wrong = ujson.copy(arguments)
    wrong("nights") = 30
    book.execute(wrong) match {
      case Left(error @ ToolCallError.InvalidArguments("book", List(_))) =>
        error.message should (include("nights").and(include("at least 1 and at most 14")))
      case other => fail(s"expected the arguments to be refused, got $other")
    }
  }

  it should "be a Left for arguments the schema cannot describe" in {
    Tool.of[WithMap, Confirmation]("scores", "Keeps scores")(_ => Right(Confirmation("1"))).isLeft shouldBe true
  }
}
