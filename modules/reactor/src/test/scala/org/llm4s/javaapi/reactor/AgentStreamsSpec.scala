package org.llm4s.javaapi.reactor

import org.llm4s.agent.events.AgentEvents
import org.llm4s.agent.graph.StreamEvent
import org.llm4s.error.RateLimitError
import org.llm4s.javaapi.{ AgentStreamListener, JMessage, LlmErrorKind, LlmException }
import org.llm4s.javaapi.StreamFixtures.*
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.{ Completion, CompletionOptions, Conversation, StreamedChunk }
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.llm4s.types.Result
import org.reactivestreams.Subscription
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import reactor.core.publisher.BaseSubscriber
import reactor.test.StepVerifier

import java.time.Duration
import java.util.concurrent.{ CopyOnWriteArrayList, CountDownLatch, TimeUnit }
import java.util.concurrent.atomic.{ AtomicInteger, AtomicReference }
import scala.jdk.CollectionConverters.*

class AgentStreamsSpec extends AnyFlatSpec with Matchers {

  private val Deadline = Duration.ofSeconds(DeadlineSeconds)

  private def expectFailure(flux: reactor.core.publisher.Flux[AgentTurnEvent], kind: LlmErrorKind): Unit =
    StepVerifier
      .create(flux)
      .expectErrorSatisfies {
        case error: LlmException => error.getKind shouldBe kind
        case other               => fail(s"not an LlmException: $other")
      }
      .verify(Deadline): Unit

  private def expectFailureAfterEvents(flux: reactor.core.publisher.Flux[AgentTurnEvent], kind: LlmErrorKind): Unit =
    StepVerifier
      .create(flux)
      .thenConsumeWhile(_.isInstanceOf[AgentTurnEvent.Event])
      .expectErrorSatisfies {
        case error: LlmException => error.getKind shouldBe kind
        case other               => fail(s"not an LlmException: $other")
      }
      .verify(Deadline): Unit

  "AgentStreams.toFlux" should "emit ordered turn events, the result, and completion" in {
    val agent  = jAgentOf(answering("answer"))()
    val events = AgentStreams.toFlux(agent, "reactor-success", "question").collectList().block(Deadline).asScala.toList
    events.last shouldBe a[AgentTurnEvent.Complete]
    events.count(_.isInstanceOf[AgentTurnEvent.Complete]) shouldBe 1
    val durableSeqs = events.collect { case e: AgentTurnEvent.Event => e.event }.collect {
      case StreamEvent.Durable(record) => record.seq
    }
    durableSeqs shouldBe durableSeqs.sorted
    events.last.asInstanceOf[AgentTurnEvent.Complete].result.answer().orElse("") shouldBe "answer"
  }

  it should "forward imported history to the agent model" in {
    val conversations = new CopyOnWriteArrayList[Conversation]()
    val model = new LLMClient {
      override def complete(c: Conversation, o: CompletionOptions): Result[Completion] = {
        conversations.add(c); Right(completion("answer"))
      }
      override def streamComplete(c: Conversation, o: CompletionOptions)(
        onChunk: StreamedChunk => Unit
      ): Result[Completion] = {
        conversations.add(c); Right(completion("answer"))
      }
      override def contextWindow: Int     = 4096
      override def reserveCompletion: Int = 256
    }
    val history = java.util.List.of(JMessage.user("Earlier question"), JMessage.assistant("Earlier answer"))
    AgentStreams.toFlux(jAgentOf(model)(), "reactor-history", "question", history).blockLast(Deadline)
    conversations.size shouldBe 1
    (conversations.get(0).messages.map(_.content).toList should contain).allOf("Earlier question", "Earlier answer")
  }

  it should "fail on subscription for a null agent or invalid arguments" in {
    expectFailure(AgentStreams.toFlux(null, "thread", "question"), LlmErrorKind.VALIDATION)
    val agent = jAgentOf(answering("answer"))()
    expectFailure(AgentStreams.toFlux(agent, null, "question"), LlmErrorKind.VALIDATION)
    expectFailure(AgentStreams.toFlux(agent, "thread", null), LlmErrorKind.VALIDATION)
    expectFailure(AgentStreams.toFlux(agent, "thread", " "), LlmErrorKind.VALIDATION)
    expectFailure(AgentStreams.toFlux(agent, "thread", "question", null), LlmErrorKind.VALIDATION)
  }

  it should "forward an asynchronous model failure as an LlmException" in {
    val agent = jAgentOf(
      new Scripted(_ => Left(RateLimitError(ProviderId("openai"))), () => Left(RateLimitError(ProviderId("openai"))))
    )()
    expectFailureAfterEvents(AgentStreams.toFlux(agent, "reactor-failure", "question"), LlmErrorKind.RATE_LIMIT)
  }

  it should "suppress a startup failure if downstream cancels while the call is starting" in {
    val startEntered = new CountDownLatch(1)
    val releaseStart = new CountDownLatch(1)
    val history = new java.util.AbstractList[JMessage] {
      override def size(): Int = 1
      override def get(index: Int): JMessage = {
        index shouldBe 0
        startEntered.countDown()
        releaseStart.await(DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
        JMessage.user("Earlier question")
      }
    }
    val model = parksOnce(deltas = 0)
    val agent = jAgentOf(model.client)(_.withStreaming())
    val first = agent
      .stream(
        "reactor-startup-race",
        "first",
        new AgentStreamListener {
          override def onEvent(event: StreamEvent): Unit = ()
        }
      )
      .get()
    model.parked.await(DeadlineSeconds, TimeUnit.SECONDS) shouldBe true

    val subscriber = new BaseSubscriber[AgentTurnEvent] {
      override def hookOnSubscribe(value: Subscription): Unit = ()
    }
    val subscribeReturned = new CountDownLatch(1)
    val subscribeThread = Thread.ofPlatform().start { () =>
      AgentStreams.toFlux(agent, "reactor-startup-race", "second", history).subscribe(subscriber)
      subscribeReturned.countDown()
    }
    startEntered.await(DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
    subscriber.isDisposed shouldBe false
    subscriber.dispose()
    subscriber.isDisposed shouldBe true
    releaseStart.countDown()
    subscribeReturned.await(DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
    subscribeThread.join()
    subscriber.isDisposed shouldBe true
    first.cancel()
  }

  it should "skip agent startup when downstream is already cancelled" in {
    val calls = new AtomicInteger(0)
    val model = new Scripted(
      _ => { calls.incrementAndGet(); Right(completion("answer")) },
      () => { calls.incrementAndGet(); Right(completion("answer")) }
    )
    val agent = jAgentOf(model)()
    val subscriber = new BaseSubscriber[AgentTurnEvent] {
      override def hookOnSubscribe(value: Subscription): Unit = dispose()
    }
    AgentStreams.toFlux(agent, "reactor-cancel-before-start", "question").subscribe(subscriber)
    subscriber.isDisposed shouldBe true
    calls.get() shouldBe 0
  }

  it should "cancel a turn on take and leave it recoverable" in {
    val model = parksOnce(deltas = 1)
    val agent = jAgentOf(model.client)(_.withStreaming())
    StepVerifier
      .create(
        AgentStreams
          .toFlux(agent, "reactor-cancel", "question")
          .filter {
            case event: AgentTurnEvent.Event => AgentEvents.TextDelta.unapply(event.event).isDefined
            case _                           => false
          }
          .take(1),
        0
      )
      .`then`(() => model.parked.await(DeadlineSeconds, TimeUnit.SECONDS) shouldBe true)
      .thenRequest(1)
      .expectNextCount(1)
      .expectComplete()
      .verify(Deadline)
    model.unparked.await(DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
    agent.streamRecover("reactor-cancel", _ => ()).get().await().get().answer().orElse("") shouldBe "recovered"
  }

  it should "complete when downstream takes the final result" in {
    val agent = jAgentOf(answering("answer"))()
    StepVerifier
      .create(
        AgentStreams.toFlux(agent, "reactor-take-result", "question").ofType(classOf[AgentTurnEvent.Complete]).take(1)
      )
      .expectNextMatches(_.result.answer().orElse("") == "answer")
      .expectComplete()
      .verify(Deadline)
  }

  it should "honour one-at-a-time demand and wait for demand before the final result" in {
    val model = new Scripted(
      onChunk => {
        onChunk(chunk(0))
        onChunk(chunk(1))
        Right(completion("answer"))
      },
      () => Right(completion("answer"))
    )
    val agent     = jAgentOf(model)(_.withStreaming())
    val reference = new CopyOnWriteArrayList[StreamEvent]()
    val direct = agent
      .stream(
        "reactor-reference",
        "question",
        new AgentStreamListener {
          override def onEvent(event: StreamEvent): Unit = reference.add(event)
        }
      )
      .get()
    direct.await().get()
    reference.size() should be > 0

    val subscriber = new OneAtATime(reference.size())
    AgentStreams.toFlux(agent, "reactor-demand", "question").subscribe(subscriber)
    subscriber.eventsDelivered.await(DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
    awaitCondition {
      val thread = subscriber.deliveryThread.get()
      thread.getState == Thread.State.WAITING &&
      thread.getStackTrace.exists(frame => frame.getMethodName == "emit" && frame.getClassName.contains("AgentStreams"))
    } shouldBe true
    subscriber.done.getCount shouldBe 1
    subscriber.events.asScala.last shouldBe a[AgentTurnEvent.Event]
    subscriber.more()
    subscriber.done.await(DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
    subscriber.events.asScala.last shouldBe a[AgentTurnEvent.Complete]
    subscriber.events.asScala.count(_.isInstanceOf[AgentTurnEvent.Complete]) shouldBe 1
    val adapted = subscriber.events.asScala.collect { case e: AgentTurnEvent.Event => e.event }.toVector
    adapted.map(eventShape) shouldBe reference.asScala.toVector.map(eventShape)
    val durableSeqs = adapted.collect { case StreamEvent.Durable(record) => record.seq }
    durableSeqs shouldBe durableSeqs.sorted
    adapted.count {
      case StreamEvent.Live(live) if live.name == AgentEvents.TextDelta.name => true; case _ => false
    } shouldBe 2
    adapted.collect {
      case StreamEvent.Live(live) if live.name == AgentEvents.TextDelta.name => live.payload("text").str
    } shouldBe
      List("x", "x")
    adapted.collect { case StreamEvent.LiveGap(count) => count } shouldBe empty
    subscriber.done.getCount shouldBe 0
  }

  it should "wake a demand wait on disposal and permit recovery" in {
    val model      = parksOnce(deltas = 1)
    val agent      = jAgentOf(model.client)(_.withStreaming())
    val subscriber = new OneAtATime(1)
    AgentStreams.toFlux(agent, "reactor-dispose", "question").subscribe(subscriber)
    model.parked.await(DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
    subscriber.firstEvent.await(DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
    awaitCondition {
      val thread = subscriber.deliveryThread.get()
      thread.getState == Thread.State.WAITING &&
      thread.getStackTrace.exists(frame => frame.getMethodName == "emit" && frame.getClassName.contains("AgentStreams"))
    } shouldBe true
    subscriber.dispose()
    model.unparked.await(DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
    agent.streamRecover("reactor-dispose", _ => ()).get().await().get().answer().orElse("") shouldBe "recovered"
  }

  it should "wait for the agent run to end on the thread that cancels the subscription" in {
    val linger = new CountDownLatch(1)
    val model  = parksOnce(deltas = 1, linger = linger)
    val subscriber = new BaseSubscriber[AgentTurnEvent] {
      override def hookOnSubscribe(subscription: Subscription): Unit = ()
    }
    AgentStreams
      .toFlux(jAgentOf(model.client)(_.withStreaming()), "reactor-blocking-cancel", "question")
      .subscribe(subscriber)
    model.parked.await(DeadlineSeconds, TimeUnit.SECONDS) shouldBe true

    val cancelReturned = new CountDownLatch(1)
    val cancelThread = Thread.ofPlatform().start { () =>
      subscriber.dispose()
      cancelReturned.countDown()
    }
    model.unparked.await(DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
    cancelReturned.getCount shouldBe 1
    linger.countDown()
    cancelReturned.await(DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
    cancelThread.join()
    subscriber.isDisposed shouldBe true
  }

  it should "report cancellation when the delivery thread is interrupted while awaiting final demand" in {
    val agent = jAgentOf(answering("answer"))()
    val eventCount = AgentStreams
      .toFlux(agent, "reactor-interrupt-count", "question")
      .filter(_.isInstanceOf[AgentTurnEvent.Event])
      .count()
      .block(Deadline)
      .intValue
    val subscriber = new OneAtATime(eventCount)
    AgentStreams.toFlux(agent, "reactor-interrupt", "question").subscribe(subscriber)
    subscriber.eventsDelivered.await(DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
    awaitCondition {
      val thread = subscriber.deliveryThread.get()
      thread.getState == Thread.State.WAITING &&
      thread.getStackTrace.exists(frame => frame.getMethodName == "emit" && frame.getClassName.contains("AgentStreams"))
    } shouldBe true
    subscriber.deliveryThread.get().interrupt()
    subscriber.failed.await(DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
    subscriber.failure.get() shouldBe a[LlmException]
    subscriber.failure.get().asInstanceOf[LlmException].getKind shouldBe LlmErrorKind.CANCELLED
    subscriber.done.getCount shouldBe 1
  }

  final private class OneAtATime(eventCount: Int) extends BaseSubscriber[AgentTurnEvent] {
    val events          = new CopyOnWriteArrayList[AgentTurnEvent]()
    val eventsDelivered = new CountDownLatch(1)
    val firstEvent      = new CountDownLatch(1)
    val done            = new CountDownLatch(1)
    val failed          = new CountDownLatch(1)
    val failure         = new AtomicReference[Throwable]()
    val requested       = new AtomicInteger(0)
    val delivered       = new AtomicInteger(0)
    val deliveryThread  = new AtomicReference[Thread]()

    override def hookOnSubscribe(subscription: Subscription): Unit = requestOne()

    override def hookOnNext(event: AgentTurnEvent): Unit = {
      events.add(event)
      event match {
        case _: AgentTurnEvent.Event =>
          deliveryThread.set(Thread.currentThread())
          firstEvent.countDown()
          if (delivered.incrementAndGet() == eventCount) eventsDelivered.countDown()
          else requestOne()
        case _: AgentTurnEvent.Complete => ()
      }
    }

    override def hookOnComplete(): Unit = done.countDown()

    override def hookOnError(error: Throwable): Unit = {
      failure.set(error)
      failed.countDown()
    }

    def more(): Unit = requestOne()

    private def requestOne(): Unit = {
      requested.incrementAndGet()
      request(1)
    }
  }

  private def eventShape(event: StreamEvent): String = event match {
    case StreamEvent.Durable(record)        => s"durable:${record.seq}:${record.event.productPrefix}"
    case StreamEvent.Live(live)             => s"live:${live.name}:${live.version}:${live.payload}"
    case StreamEvent.LiveGap(count)         => s"gap:$count"
    case StreamEvent.Nested(_, nested)      => s"nested:${eventShape(nested)}"
    case StreamEvent.Disconnected(seq, why) => s"disconnected:$seq:${why.productPrefix}"
  }
}
