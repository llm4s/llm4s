package org.llm4s.pekko

import org.apache.pekko.Done
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.stream.scaladsl.{ Keep, Sink }
import org.apache.pekko.stream.testkit.scaladsl.TestSink
import org.llm4s.error.{ CancelledError, NetworkError, ValidationError }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.{ ResponseFormat, StreamedChunk }
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }
import org.llm4s.toolapi.{ ObjectSchema, Schema }
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.TimeUnit
import scala.concurrent.{ Await, ExecutionContext, Future }
import scala.concurrent.duration.*
import upickle.default.{ macroRW, ReadWriter }

class LLMClientPekkoSpec extends AnyFlatSpec with TestTimeLimit with Matchers with BeforeAndAfterAll {

  implicit private val system: ActorSystem = ActorSystem("llm-client-pekko-spec")
  private val ec: ExecutionContext         = ExecutionContext.global

  override def afterAll(): Unit = {
    Await.result(system.terminate(), 30.seconds): Unit
    super.afterAll()
  }

  private val Patience = 30.seconds

  // #4564: the same small schema the core structured-output suite uses
  case class Invoice(vendor: String, amount: Double)
  object Invoice { implicit val rw: ReadWriter[Invoice] = macroRW }

  private val invoiceSchema: ObjectSchema[Invoice] = Schema
    .`object`[Invoice]("An invoice")
    .withRequiredField("vendor", Schema.string("Vendor name"))
    .withRequiredField("amount", Schema.number("Invoice amount"))

  private def structured(client: LLMClient): Future[Invoice] =
    LLMClientPekko(client).completeStructured(Fixtures.conversation, invoiceSchema)(using
      summon[upickle.default.Reader[Invoice]]
    )(using ec)

  private def contents(chunks: Seq[StreamedChunk]): Seq[String] = chunks.map(_.id)

  private def chunksClient(n: Int): Fixtures.Scripted =
    new Fixtures.Scripted(onChunk => {
      (0 until n).foreach(i => onChunk(Fixtures.chunk(i)))
      Right(Fixtures.completion)
    })

  "LLMClientPekko.streamComplete" should "emit the provider's chunks in order, then complete" in {
    val chunks = Await.result(
      LLMClientPekko(chunksClient(5)).streamComplete(Fixtures.conversation).runWith(Sink.seq),
      Patience
    )
    contents(chunks) shouldBe (0 until 5).map(i => s"c$i")
  }

  it should "complete an empty stream" in {
    val chunks = Await.result(
      LLMClientPekko(chunksClient(0)).streamComplete(Fixtures.conversation).runWith(Sink.seq),
      Patience
    )
    chunks shouldBe empty
  }

  it should "pass the conversation and the options to the provider" in {
    val seen = new java.util.concurrent.atomic.AtomicReference[(Int, Double)]((-1, Double.NaN))
    val client = new LLMClientStub((conversation, options, _) => {
      seen.set((conversation.messages.size, options.temperature.getOrElse(Double.NaN)))
      Right(Fixtures.completion)
    })
    val options = org.llm4s.llmconnect.model.CompletionOptions(temperature = Some(0.25))
    Await.result(LLMClientPekko(client).streamComplete(Fixtures.conversation, options).runWith(Sink.seq), Patience)
    seen.get shouldBe ((1, 0.25))
  }

  it should "emit the chunks received before a failure, then fail with the LLMError" in {
    val error = NetworkError("down", None, "http://x")
    val client = new Fixtures.Scripted(onChunk => {
      onChunk(Fixtures.chunk(0))
      onChunk(Fixtures.chunk(1))
      Left(error)
    })
    val probe = LLMClientPekko(client).streamComplete(Fixtures.conversation).runWith(TestSink[StreamedChunk]())
    probe.within(Patience) {
      probe.request(10)
      probe.expectNext().id shouldBe "c0"
      probe.expectNext().id shouldBe "c1"
      probe.expectError() match {
        case e: LLMException => e.error shouldBe error
        case other           => fail(s"expected an LLMException, got $other")
      }
    }
  }

  it should "fail with the LLMError when the provider fails before any chunk" in {
    val client = new Fixtures.Scripted(_ => Left(NetworkError("down", None, "http://x")))
    val failure = Await.result(
      LLMClientPekko(client).streamComplete(Fixtures.conversation).runWith(Sink.seq).failed,
      Patience
    )
    failure match {
      case e: LLMException => e.error shouldBe a[NetworkError]
      case other           => fail(s"expected an LLMException, got $other")
    }
  }

  it should "fail the stream when the provider throws instead of returning a Left" in {
    final class Thrown extends RuntimeException("thrown")
    val client = new Fixtures.Scripted(_ => throw new Thrown)
    Await.result(
      LLMClientPekko(client).streamComplete(Fixtures.conversation).runWith(Sink.seq).failed,
      Patience
    ) shouldBe a[Thrown]
  }

  it should "block the provider's thread while the buffer is full, and drop nothing" in {
    val n        = 500
    val counting = new Fixtures.Counting(n)
    val probe = LLMClientPekko(counting.client)
      .streamComplete(Fixtures.conversation, bufferSize = 8)
      .runWith(TestSink[StreamedChunk]())
    // no demand: the provider fills the buffer (8 chunks) and blocks starting its 9th
    Fixtures.awaitCondition(counting.entered.get == 9 && Fixtures.isWaiting(counting.thread.get)) shouldBe true
    counting.entered.get shouldBe 9
    counting.finished.get shouldBe false
    probe.within(Patience) {
      probe.request(n.toLong)
      (0 until n).foreach(i => probe.expectNext().id shouldBe s"c$i")
      probe.expectComplete()
    }
    counting.finished.get shouldBe true
    counting.returned.get shouldBe n
  }

  it should "interrupt the provider's thread when the consumer cancels while the provider is parked" in {
    val parks = new Fixtures.ParksAfterFirst
    val probe = LLMClientPekko(parks.client).streamComplete(Fixtures.conversation).runWith(TestSink[StreamedChunk]())
    probe.request(1)
    probe.within(Patience)(probe.expectNext().id) shouldBe "c1"
    parks.started.await(Fixtures.DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
    probe.cancel()
    parks.exited.await(Fixtures.PromptSeconds, TimeUnit.SECONDS) shouldBe true
    parks.interruptions.get shouldBe 1
  }

  it should "interrupt the provider's thread when a stage downstream stops early" in {
    val parks = new Fixtures.ParksAfterFirst
    val first = Await.result(
      LLMClientPekko(parks.client).streamComplete(Fixtures.conversation).take(1).runWith(Sink.seq),
      Patience
    )
    contents(first) shouldBe Seq("c1")
    parks.exited.await(Fixtures.PromptSeconds, TimeUnit.SECONDS) shouldBe true
    parks.interruptions.get shouldBe 1
  }

  it should "interrupt a provider blocked on a full buffer when the consumer cancels" in {
    val counting = new Fixtures.Counting(10000)
    val probe = LLMClientPekko(counting.client)
      .streamComplete(Fixtures.conversation, bufferSize = 4)
      .runWith(TestSink[StreamedChunk]())
    Fixtures.awaitCondition(counting.entered.get == 5 && Fixtures.isWaiting(counting.thread.get)) shouldBe true
    probe.cancel()
    counting.exited.await(Fixtures.PromptSeconds, TimeUnit.SECONDS) shouldBe true
    counting.interrupted.get shouldBe true
    counting.finished.get shouldBe false
  }

  it should "end the provider's thread once the stream has completed" in {
    val counting = new Fixtures.Counting(3)
    Await.result(LLMClientPekko(counting.client).streamComplete(Fixtures.conversation).runWith(Sink.seq), Patience)
    counting.exited.await(Fixtures.PromptSeconds, TimeUnit.SECONDS) shouldBe true
    Fixtures.awaitCondition(!counting.thread.get.isAlive) shouldBe true
  }

  it should "materialize a Future[Done] that completes once the provider call has returned" in {
    val counting = new Fixtures.Counting(3)
    val (done, chunks) =
      LLMClientPekko(counting.client).streamComplete(Fixtures.conversation).toMat(Sink.seq)(Keep.both).run()
    Await.result(chunks, Patience) should have size 3
    Await.result(done, Patience) shouldBe Done
    counting.exited.getCount shouldBe 0
  }

  it should "complete the Future[Done] after a cancellation only once the interrupted call has returned" in {
    val parks = new Fixtures.ParksAfterFirst
    val (done, probe) = LLMClientPekko(parks.client)
      .streamComplete(Fixtures.conversation)
      .toMat(TestSink[StreamedChunk]())(Keep.both)
      .run()
    probe.request(1)
    probe.within(Patience)(probe.expectNext().id) shouldBe "c1"
    parks.started.await(Fixtures.DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
    done.isCompleted shouldBe false
    probe.cancel()
    Await.result(done, Patience) shouldBe Done
    // the provider has given up by then: its thread is free and nothing is left running
    parks.exited.getCount shouldBe 0
    parks.interruptions.get shouldBe 1
  }

  it should "succeed the Future[Done] when the stream fails" in {
    val failing = new LLMClientStub((_, _, _) => Left(NetworkError("down", None, "http://x")))
    val (done, chunks) =
      LLMClientPekko(failing).streamComplete(Fixtures.conversation).toMat(Sink.seq)(Keep.both).run()
    Await.result(chunks.failed, Patience) shouldBe a[LLMException]
    Await.result(done, Patience) shouldBe Done
  }

  it should "complete the Future[Done] at once for a buffer below 1" in {
    val (done, chunks) = LLMClientPekko(chunksClient(2))
      .streamComplete(Fixtures.conversation, bufferSize = 0)
      .toMat(Sink.seq)(Keep.both)
      .run()
    Await.result(chunks.failed, Patience) shouldBe a[LLMException]
    Await.result(done, Patience) shouldBe Done
  }

  it should "call the provider once per materialization, and only when materialized" in {
    val client = chunksClient(2)
    val stream = LLMClientPekko(client).streamComplete(Fixtures.conversation)
    client.streamCalls.get shouldBe 0
    Await.result(stream.runWith(Sink.seq), Patience)
    Await.result(stream.runWith(Sink.seq), Patience)
    client.streamCalls.get shouldBe 2
  }

  it should "fail at once for a buffer below 1" in {
    val client = chunksClient(2)
    val failure = Await.result(
      LLMClientPekko(client).streamComplete(Fixtures.conversation, bufferSize = 0).runWith(Sink.seq).failed,
      Patience
    )
    failure match {
      case e: LLMException => e.error shouldBe a[ValidationError]
      case other           => fail(s"expected an LLMException, got $other")
    }
    client.streamCalls.get shouldBe 0
  }

  "LLMClientPekko.complete" should "return the provider's completion" in {
    val client = new Fixtures.Scripted(onComplete = () => Right(Fixtures.completion))
    Await.result(
      LLMClientPekko(client).complete(Fixtures.conversation)(using ec),
      Patience
    ) shouldBe Fixtures.completion
  }

  it should "fail with the LLMError when the provider returns a Left" in {
    val client  = new Fixtures.Scripted(onComplete = () => Left(CancelledError("test")))
    val failure = Await.result(LLMClientPekko(client).complete(Fixtures.conversation)(using ec).failed, Patience)
    failure match {
      case e: LLMException => e.error shouldBe a[CancelledError]
      case other           => fail(s"expected an LLMException, got $other")
    }
  }

  "LLMClientPekko.agent" should "build an AgentPekko over the client" in {
    val client = new Fixtures.Scripted(onComplete = () => Right(Fixtures.completion))
    LLMClientPekko(client).agent("pekko-agent")() should matchPattern { case Right(_: AgentPekko) => }
  }

  it should "return the builder's error when the agent does not build" in {
    val client = new Fixtures.Scripted()
    LLMClientPekko(client).agent("")() should matchPattern { case Left(_) => }
  }

  // #4564: completeStructured, the typed reply the bridge was missing
  "LLMClientPekko.completeStructured" should "return the typed value from a valid reply (#4564)" in {
    val client = ScriptedLLMClient.sequence(Reply.text("""{"vendor":"Acme","amount":12.5}"""))

    Await.result(structured(client), Patience) shouldBe Invoice("Acme", 12.5)
  }

  it should "fail with a structured_output ValidationError for a reply that is not JSON (#4564)" in {
    val client  = ScriptedLLMClient.sequence(Reply.text("not json at all"))
    val failure = Await.result(structured(client).failed, Patience)

    failure match {
      case e: LLMException =>
        e.error should matchPattern { case v: ValidationError if v.field == "structured_output" => }
      case other => fail(s"expected an LLMException, got $other")
    }
  }

  it should "request the schema as a JSON-schema response format (#4564)" in {
    val client = ScriptedLLMClient.sequence(Reply.text("""{"vendor":"Acme","amount":1.0}"""))

    Await.result(structured(client), Patience)

    client.lastCall.get.options.responseFormat should matchPattern { case Some(_: ResponseFormat.JsonSchema) => }
  }
}
