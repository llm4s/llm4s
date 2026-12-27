package org.llm4s.llmconnect

import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.llmconnect.model._
import org.llm4s.testutil.SmallStack
import org.llm4s.toolapi.{ ObjectSchema, Schema }
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import upickle.default.{ macroRW, ReadWriter }
import java.time.Instant

class StructuredOutputSpec extends AnyFlatSpec with Matchers {

  case class Invoice(vendor: String, amount: Double)
  object Invoice { implicit val rw: ReadWriter[Invoice] = macroRW }

  val invoiceSchema: ObjectSchema[Invoice] = Schema
    .`object`[Invoice]("An invoice")
    .withRequiredField("vendor", Schema.string("Vendor name"))
    .withRequiredField("amount", Schema.number("Invoice amount"))

  val conversation: Conversation = Conversation(Seq(UserMessage("Extract invoice")))

  def makeCompletion(content: String): Completion =
    Completion(
      id = "test-id",
      created = Instant.EPOCH,
      model = ModelName("test-model"),
      message = AssistantMessage(Some(content))
    )

  class StubClient(stubResponse: org.llm4s.types.Result[Completion]) extends LLMClient {
    var lastOptions: CompletionOptions = CompletionOptions()

    def complete(conversation: Conversation, options: CompletionOptions): org.llm4s.types.Result[Completion] = {
      lastOptions = options
      stubResponse
    }
    def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): org.llm4s.types.Result[Completion] =
      stubResponse
    def contextWindow: Int     = 4096
    def reserveCompletion: Int = 512
  }

  "completeStructured" should "parse valid JSON into the target type" in {
    val json   = """{"vendor":"Acme","amount":99.99}"""
    val stub   = new StubClient(Right(makeCompletion(json)))
    val result = stub.completeStructured[Invoice](conversation, invoiceSchema)
    result shouldBe Right(Invoice("Acme", 99.99))
  }

  it should "parse JSON wrapped in a ```json code fence" in {
    val raw    = "```json\n{\"vendor\":\"Acme\",\"amount\":1.5}\n```"
    val stub   = new StubClient(Right(makeCompletion(raw)))
    val result = stub.completeStructured[Invoice](conversation, invoiceSchema)
    result shouldBe Right(Invoice("Acme", 1.5))
  }

  it should "parse JSON wrapped in a bare code fence with surrounding whitespace" in {
    val raw    = "  ```\n{\"vendor\":\"Acme\",\"amount\":2.0}\n```  \n"
    val stub   = new StubClient(Right(makeCompletion(raw)))
    val result = stub.completeStructured[Invoice](conversation, invoiceSchema)
    result shouldBe Right(Invoice("Acme", 2.0))
  }

  it should "parse JSON surrounded by prose" in {
    val raw    = "Sure! Here is the invoice:\n{\"vendor\":\"Acme\",\"amount\":3.0}\nLet me know if you need more."
    val stub   = new StubClient(Right(makeCompletion(raw)))
    val result = stub.completeStructured[Invoice](conversation, invoiceSchema)
    result shouldBe Right(Invoice("Acme", 3.0))
  }

  it should "parse the object in a reply that cites a source before it" in {
    val raw  = "According to source [1], the invoice is: {\"vendor\":\"Acme\",\"amount\":3.5}"
    val stub = new StubClient(Right(makeCompletion(raw)))
    stub.completeStructured[Invoice](conversation, invoiceSchema) shouldBe Right(Invoice("Acme", 3.5))
  }

  it should "not take the first object of a list for the answer" in {
    val raw  = "Two invoices: [{\"vendor\":\"Acme\",\"amount\":1.0},{\"vendor\":\"Bolt\",\"amount\":2.0}]"
    val stub = new StubClient(Right(makeCompletion(raw)))
    stub.completeStructured[Invoice](conversation, invoiceSchema).isLeft shouldBe true
  }

  it should "extract a balanced object when strings contain braces and escaped quotes" in {
    val raw    = "Result: {\"vendor\":\"Ac}me \\\"{Co}\\\"\",\"amount\":4.0} done {"
    val stub   = new StubClient(Right(makeCompletion(raw)))
    val result = stub.completeStructured[Invoice](conversation, invoiceSchema)
    result shouldBe Right(Invoice("Ac}me \"{Co}\"", 4.0))
  }

  it should "parse fenced JSON preceded by prose" in {
    val raw    = "Here you go:\n```json\n{\"vendor\":\"Acme\",\"amount\":5.5}\n```"
    val stub   = new StubClient(Right(makeCompletion(raw)))
    val result = stub.completeStructured[Invoice](conversation, invoiceSchema)
    result shouldBe Right(Invoice("Acme", 5.5))
  }

  it should "return ValidationError for an unbalanced JSON fragment" in {
    val stub   = new StubClient(Right(makeCompletion("""Here: {"vendor":"Acme""")))
    val result = stub.completeStructured[Invoice](conversation, invoiceSchema)
    result.isLeft shouldBe true
  }

  it should "set ResponseFormat.JsonSchema on the options" in {
    val json = """{"vendor":"Acme","amount":1.0}"""
    val stub = new StubClient(Right(makeCompletion(json)))
    stub.completeStructured[Invoice](conversation, invoiceSchema)
    stub.lastOptions.responseFormat shouldBe a[Some[_]]
    stub.lastOptions.responseFormat.get shouldBe a[ResponseFormat.JsonSchema]
  }

  it should "forward caller-supplied temperature alongside the response format" in {
    val json = """{"vendor":"X","amount":0.0}"""
    val opts = CompletionOptions(temperature = Some(0.2))
    val stub = new StubClient(Right(makeCompletion(json)))
    stub.completeStructured[Invoice](conversation, invoiceSchema, opts)
    stub.lastOptions.temperature shouldBe Some(0.2)
  }

  it should "return ValidationError when the response is not valid JSON" in {
    val stub   = new StubClient(Right(makeCompletion("not json at all")))
    val result = stub.completeStructured[Invoice](conversation, invoiceSchema)
    result.isLeft shouldBe true
    result.swap.foreach(err => err.message should include("not valid JSON"))
  }

  it should "return ValidationError when JSON does not match the expected schema" in {
    val stub   = new StubClient(Right(makeCompletion("""{"wrong":true}""")))
    val result = stub.completeStructured[Invoice](conversation, invoiceSchema)
    result.isLeft shouldBe true
    result.swap.foreach(err => err.message should include("expected schema"))
  }

  it should "propagate provider failures unchanged" in {
    import org.llm4s.error.AuthenticationError
    val stub   = new StubClient(Left(AuthenticationError(ProviderId("test"), "bad key")))
    val result = stub.completeStructured[Invoice](conversation, invoiceSchema)
    result shouldBe Left(AuthenticationError(ProviderId("test"), "bad key"))
  }

  it should "tolerate extra JSON fields not in the schema" in {
    val json   = """{"vendor":"Acme","amount":5.0,"extra":"ignored"}"""
    val stub   = new StubClient(Right(makeCompletion(json)))
    val result = stub.completeStructured[Invoice](conversation, invoiceSchema)
    result shouldBe Right(Invoice("Acme", 5.0))
  }

  // The reply is model output: nested too deeply to parse, it is a Left naming the problem, not a
  // StackOverflowError escaping the Result (#1562). On a 1 MB stack, so the outcome is deterministic.
  it should "return ValidationError, not overflow the stack, when the reply is nested too deeply to parse" in {
    val inputs = Seq("[" * 100000, "[" * 100000 + "]" * 100000, "```json\n" + "{\"a\":" * 100000 + "\n```")
    inputs.foreach { deep =>
      val stub = new StubClient(Right(makeCompletion(deep)))
      withClue(s"input starting ${deep.take(12)}: ") {
        SmallStack.run(stub.completeStructured[Invoice](conversation, invoiceSchema)) match {
          case Right(Left(err: org.llm4s.error.ValidationError)) =>
            err.field shouldBe "structured_output"
            err.message should include("not valid JSON")
            err.message should include("512")
          case other => fail(s"expected Right(Left(ValidationError)), got $other")
        }
      }
    }
  }
}
