package org.llm4s.zio

import org.llm4s.types.ProviderModelTypes.{ ModelName, ProviderName }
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
import zio.{ Chunk, Ref, ZIO }
import zio.durationInt
import zio.test.*
import upickle.default.{ macroRW, ReadWriter }
import java.time.Instant

object LLMClientZSpec extends ZIOSpecDefault {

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

  val spec =
    suite("LLMClientZ")(
      // #3159: a client for a named provider section, not only the default (core's test application.conf)
      test("layerFor acquires a client for the named provider section") {
        ZIO
          .serviceWith[LLMClientZ](_ => "acquired")
          .provideLayer(LLMClientZ.layerFor(ProviderName("fixturechat-main")))
          .map(r => assertTrue(r == "acquired"))
      },
      test("layerFor fails with the configuration's error for a section that does not exist") {
        ZIO
          .serviceWith[LLMClientZ](_ => ())
          .provideLayer(LLMClientZ.layerFor(ProviderName("no-such-section")))
          .flip
          .map(e => assertTrue(e.message.contains("no-such-section")))
      },
      test("complete returns the completion value") {
        for {
          c <- LLMClientZ(mockClient(testCompletion)).complete(testConversation)
        } yield assertTrue(c.content == "hello") && assertTrue(c.id == "test-id")
      },
      test("complete propagates LLMError on failure") {
        LLMClientZ(failingClient)
          .complete(testConversation)
          .flip
          .map(err => assertTrue(err == SimpleError("boom")))
      },
      test("streamComplete emits all chunks") {
        val chunks = Seq(
          StreamedChunk(id = "c1", contentDelta = Some("hi")),
          StreamedChunk(id = "c2", contentDelta = Some(" there"))
        )
        for {
          emitted <- LLMClientZ(mockClient(testCompletion, chunks))
            .streamComplete(testConversation)
            .runCollect
        } yield assertTrue(emitted.length == 2) && assertTrue(emitted.head.id == "c1")
      },
      test("streamComplete propagates LLMError on failure") {
        LLMClientZ(failingClient)
          .streamComplete(testConversation)
          .runCollect
          .flip
          .map(err => assertTrue(err == SimpleError("boom")))
      },
      test("streamComplete delivers the first chunk before the underlying call finishes") {
        val released = new java.util.concurrent.CountDownLatch(1)
        val client = new LLMClient {
          def complete(c: Conversation, o: CompletionOptions): Result[Completion] = Right(testCompletion)
          def streamComplete(c: Conversation, o: CompletionOptions)(
            onChunk: StreamedChunk => Unit
          ): Result[Completion] = {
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
        LLMClientZ(client)
          .streamComplete(testConversation)
          .tap(c => ZIO.succeed(if (c.id == "c1") released.countDown()))
          .runCollect
          .map(emitted => assertTrue(emitted.map(_.id) == Chunk("c1", "c2")))
      },
      test("streamComplete emits chunks received before a mid-stream error, then fails") {
        val client = new LLMClient {
          def complete(c: Conversation, o: CompletionOptions): Result[Completion] = Right(testCompletion)
          def streamComplete(c: Conversation, o: CompletionOptions)(
            onChunk: StreamedChunk => Unit
          ): Result[Completion] = {
            onChunk(StreamedChunk(id = "c1", contentDelta = Some("a")))
            onChunk(StreamedChunk(id = "c2", contentDelta = Some("b")))
            Left(SimpleError("mid-stream"))
          }
          def contextWindow: Int     = 4096
          def reserveCompletion: Int = 256
        }
        for {
          seen <- Ref.make(Chunk.empty[String])
          err <- LLMClientZ(client)
            .streamComplete(testConversation)
            .tap(c => seen.update(_ :+ c.id))
            .runDrain
            .flip
          ids <- seen.get
        } yield assertTrue(ids == Chunk("c1", "c2")) && assertTrue(err == SimpleError("mid-stream"))
      },
      test("streamComplete interrupts the underlying call when the consumer stops early") {
        val interrupted  = new java.util.concurrent.CountDownLatch(1)
        val sawInterrupt = new java.util.concurrent.atomic.AtomicBoolean(false)
        val client = new LLMClient {
          def complete(c: Conversation, o: CompletionOptions): Result[Completion] = Right(testCompletion)
          def streamComplete(c: Conversation, o: CompletionOptions)(
            onChunk: StreamedChunk => Unit
          ): Result[Completion] = {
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
        for {
          taken <- LLMClientZ(client).streamComplete(testConversation).take(1).runCollect
          ok <- ZIO
            .attemptBlocking(interrupted.await(Fixtures.DeadlineSeconds, java.util.concurrent.TimeUnit.SECONDS))
            .orDie
        } yield assertTrue(taken.map(_.id) == Chunk("c1")) && assertTrue(ok) && assertTrue(sawInterrupt.get())
      },
      // #4564: completeStructured, the typed reply the effect bridge was missing
      test("completeStructured returns the typed value from a valid reply (#4564)") {
        val client = ScriptedLLMClient.sequence(Reply.text("""{"vendor":"Acme","amount":12.5}"""))
        LLMClientZ(client)
          .completeStructured(testConversation, invoiceSchema)
          .map(invoice => assertTrue(invoice == Invoice("Acme", 12.5)))
      },
      test("completeStructured fails with a structured_output ValidationError for a reply that is not JSON (#4564)") {
        val client = ScriptedLLMClient.sequence(Reply.text("not json at all"))
        LLMClientZ(client)
          .completeStructured(testConversation, invoiceSchema)
          .flip
          .map(error =>
            assertTrue(error match {
              case e: ValidationError => e.field == "structured_output"
              case _                  => false
            })
          )
      },
      test("completeStructured requests the schema as a JSON-schema response format (#4564)") {
        val client = ScriptedLLMClient.sequence(Reply.text("""{"vendor":"Acme","amount":1.0}"""))
        for {
          _ <- LLMClientZ(client).completeStructured(testConversation, invoiceSchema)
        } yield assertTrue(
          client.lastCall.exists(_.options.responseFormat.exists(_.isInstanceOf[ResponseFormat.JsonSchema]))
        )
      },
      test("completeStructured interrupts the underlying call when the fiber is interrupted (#4564)") {
        val started      = new java.util.concurrent.CountDownLatch(1)
        val sawInterrupt = new java.util.concurrent.atomic.AtomicBoolean(false)
        val client = new LLMClient {
          def complete(c: Conversation, o: CompletionOptions): Result[Completion] = {
            started.countDown()
            sawInterrupt.set(Fixtures.parkUntilInterrupted())
            Left(SimpleError("interrupted"))
          }
          def streamComplete(c: Conversation, o: CompletionOptions)(
            onChunk: StreamedChunk => Unit
          ): Result[Completion] = Right(testCompletion)
          def contextWindow: Int     = 4096
          def reserveCompletion: Int = 256
        }
        for {
          fiber <- LLMClientZ(client).completeStructured(testConversation, invoiceSchema).fork
          awaited <- ZIO
            .attemptBlocking(started.await(Fixtures.DeadlineSeconds, java.util.concurrent.TimeUnit.SECONDS))
            .orDie
          interrupted <- fiber.interrupt.timeout(zio.Duration.fromSeconds(Fixtures.PromptSeconds))
        } yield assertTrue(awaited) && assertTrue(interrupted.isDefined) && assertTrue(sawInterrupt.get())
      }
    ) @@ TestAspect.timeout(120.seconds)
}
