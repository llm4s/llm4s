package org.llm4s.effect.cats

import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.testutil.TestTimeLimit

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import org.llm4s.agent.testkit.Fixtures
import org.llm4s.error.{ CancelledError, SimpleError, ValidationError }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.{
  AssistantMessage,
  Completion,
  CompletionOptions,
  Conversation,
  ResponseFormat,
  StreamedChunk,
  UserMessage
}
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }
import org.llm4s.toolapi.{ ObjectSchema, Schema }
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import upickle.default.{ macroRW, ReadWriter }
import java.time.Instant

class LLMClientIOSpec extends AnyFlatSpec with TestTimeLimit with Matchers {

  private val testCompletion = Completion(
    id = "test-id",
    created = Instant.EPOCH,
    model = ModelName("test-model"),
    message = AssistantMessage(Some("hello"))
  )

  private val testConversation = Conversation(Seq(UserMessage("ping")))

  // #4564: the same small schema the core structured-output suite uses
  case class Invoice(vendor: String, amount: Double)
  object Invoice { implicit val rw: ReadWriter[Invoice] = macroRW }

  private val invoiceSchema: ObjectSchema[Invoice] = Schema
    .`object`[Invoice]("An invoice")
    .withRequiredField("vendor", Schema.string("Vendor name"))
    .withRequiredField("amount", Schema.number("Invoice amount"))

  private def mockClient(completion: Completion, chunks: Seq[StreamedChunk] = Seq.empty): LLMClient =
    new LLMClient {
      def complete(c: Conversation, o: CompletionOptions): Result[Completion] = Right(completion)
      def streamComplete(c: Conversation, o: CompletionOptions)(onChunk: StreamedChunk => Unit): Result[Completion] = {
        chunks.foreach(onChunk)
        Right(completion)
      }
      def contextWindow: Int     = 4096
      def reserveCompletion: Int = 256
    }

  private val failingClient: LLMClient = new LLMClient {
    def complete(c: Conversation, o: CompletionOptions): Result[Completion] =
      Left(SimpleError("boom"))
    def streamComplete(c: Conversation, o: CompletionOptions)(onChunk: StreamedChunk => Unit): Result[Completion] =
      Left(SimpleError("boom"))
    def contextWindow: Int     = 4096
    def reserveCompletion: Int = 256
  }

  "LLMClientIO.complete" should "return the completion from the underlying client" in {
    val c = LLMClientIO[IO](mockClient(testCompletion)).complete(testConversation).unsafeRunSync()
    c.content shouldBe "hello"
    c.id shouldBe "test-id"
  }

  it should "raise LLMException when the underlying client returns Left" in {
    a[LLMException] should be thrownBy {
      LLMClientIO[IO](failingClient).complete(testConversation).unsafeRunSync()
    }
  }

  "LLMClientIO.streamComplete" should "emit all chunks from the underlying streaming call" in {
    val chunks = Seq(
      StreamedChunk(id = "c1", contentDelta = Some("hi")),
      StreamedChunk(id = "c2", contentDelta = Some(" world"))
    )
    val emitted = LLMClientIO[IO](mockClient(testCompletion, chunks))
      .streamComplete(testConversation)
      .compile
      .toList
      .unsafeRunSync()
    emitted.length shouldBe 2
    emitted.head.id shouldBe "c1"
  }

  it should "raise LLMException on stream error" in {
    a[LLMException] should be thrownBy {
      LLMClientIO[IO](failingClient)
        .streamComplete(testConversation)
        .compile
        .drain
        .unsafeRunSync()
    }
  }

  it should "deliver the first chunk before the underlying call finishes" in {
    val released = new java.util.concurrent.CountDownLatch(1)
    val client = new LLMClient {
      def complete(c: Conversation, o: CompletionOptions): Result[Completion] = Right(testCompletion)
      def streamComplete(c: Conversation, o: CompletionOptions)(onChunk: StreamedChunk => Unit): Result[Completion] = {
        onChunk(StreamedChunk(id = "c1", contentDelta = Some("a")))
        // Only returns normally if the consumer observed c1 while this call is still running.
        if (released.await(Fixtures.DeadlineSeconds, java.util.concurrent.TimeUnit.SECONDS)) {
          onChunk(StreamedChunk(id = "c2", contentDelta = Some("b")))
          Right(testCompletion)
        } else Left(SimpleError("first chunk was not delivered incrementally"))
      }
      def contextWindow: Int     = 4096
      def reserveCompletion: Int = 256
    }
    val emitted = LLMClientIO[IO](client)
      .streamComplete(testConversation)
      .evalTap(c => IO(if (c.id == "c1") released.countDown()))
      .compile
      .toList
      .unsafeRunSync()
    emitted.map(_.id) shouldBe List("c1", "c2")
  }

  it should "emit chunks received before a mid-stream error, then fail" in {
    val client = new LLMClient {
      def complete(c: Conversation, o: CompletionOptions): Result[Completion] = Right(testCompletion)
      def streamComplete(c: Conversation, o: CompletionOptions)(onChunk: StreamedChunk => Unit): Result[Completion] = {
        onChunk(StreamedChunk(id = "c1", contentDelta = Some("a")))
        onChunk(StreamedChunk(id = "c2", contentDelta = Some("b")))
        Left(SimpleError("mid-stream"))
      }
      def contextWindow: Int     = 4096
      def reserveCompletion: Int = 256
    }
    val out = LLMClientIO[IO](client).streamComplete(testConversation).attempt.compile.toList.unsafeRunSync()
    out.map(_.map(_.id).left.map(_.getClass)) shouldBe List(
      Right("c1"),
      Right("c2"),
      Left(classOf[LLMException])
    )
  }

  it should "interrupt the underlying call when the consumer stops early" in {
    val interrupted  = new java.util.concurrent.CountDownLatch(1)
    val sawInterrupt = new java.util.concurrent.atomic.AtomicBoolean(false)
    val client = new LLMClient {
      def complete(c: Conversation, o: CompletionOptions): Result[Completion] = Right(testCompletion)
      def streamComplete(c: Conversation, o: CompletionOptions)(onChunk: StreamedChunk => Unit): Result[Completion] = {
        // A cancellation that lands while `onChunk` waits for the chunk to be taken is thrown from
        // it as InterruptedException; one that lands later sets the flag, ending the park.
        val delivered = CancelledError.catchInterrupt(onChunk(StreamedChunk(id = "c1", contentDelta = Some("a"))))
        // The call may only end because it was interrupted, never because the park ran out.
        sawInterrupt.set(delivered.isLeft || Fixtures.parkUntilInterrupted())
        interrupted.countDown()
        Left(SimpleError("interrupted"))
      }
      def contextWindow: Int     = 4096
      def reserveCompletion: Int = 256
    }
    val taken = LLMClientIO[IO](client).streamComplete(testConversation).take(1).compile.toList.unsafeRunSync()
    taken.map(_.id) shouldBe List("c1")
    interrupted.await(Fixtures.DeadlineSeconds, java.util.concurrent.TimeUnit.SECONDS) shouldBe true
    withClue("provider thread was never interrupted: ")(sawInterrupt.get() shouldBe true)
  }

  // #4564: completeStructured, the typed reply the effect bridge was missing
  "LLMClientIO.completeStructured" should "return the typed value from a valid reply (#4564)" in {
    val client = ScriptedLLMClient.sequence(Reply.text("""{"vendor":"Acme","amount":12.5}"""))

    LLMClientIO[IO](client).completeStructured(testConversation, invoiceSchema).unsafeRunSync() shouldBe
      Invoice("Acme", 12.5)
  }

  it should "raise an LLMException carrying a structured_output ValidationError for a reply that is not JSON (#4564)" in {
    val client = ScriptedLLMClient.sequence(Reply.text("not json at all"))

    val error = the[LLMException] thrownBy LLMClientIO[IO](client)
      .completeStructured(testConversation, invoiceSchema)
      .unsafeRunSync()

    error.error should matchPattern { case e: ValidationError if e.field == "structured_output" => }
  }

  it should "request the schema as a JSON-schema response format (#4564)" in {
    val client = ScriptedLLMClient.sequence(Reply.text("""{"vendor":"Acme","amount":1.0}"""))

    LLMClientIO[IO](client).completeStructured(testConversation, invoiceSchema).unsafeRunSync()

    client.lastCall.get.options.responseFormat should matchPattern { case Some(_: ResponseFormat.JsonSchema) => }
  }

  it should "interrupt the underlying call when the fiber is cancelled (#4564)" in {
    val started      = new java.util.concurrent.CountDownLatch(1)
    val sawInterrupt = new java.util.concurrent.atomic.AtomicBoolean(false)
    val client = new LLMClient {
      def complete(c: Conversation, o: CompletionOptions): Result[Completion] = {
        started.countDown()
        sawInterrupt.set(Fixtures.parkUntilInterrupted())
        Left(SimpleError("interrupted"))
      }
      def streamComplete(c: Conversation, o: CompletionOptions)(onChunk: StreamedChunk => Unit): Result[Completion] =
        Right(testCompletion)
      def contextWindow: Int     = 4096
      def reserveCompletion: Int = 256
    }

    val fiber = LLMClientIO[IO](client).completeStructured(testConversation, invoiceSchema).start.unsafeRunSync()

    started.await(Fixtures.DeadlineSeconds, java.util.concurrent.TimeUnit.SECONDS) shouldBe true
    fiber.cancel.unsafeRunSync()
    withClue("provider thread was never interrupted: ")(sawInterrupt.get() shouldBe true)
  }
}
