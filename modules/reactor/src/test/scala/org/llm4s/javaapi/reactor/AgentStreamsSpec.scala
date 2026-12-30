package org.llm4s.javaapi.reactor

import org.llm4s.agent.events.AgentEvents
import org.llm4s.agent.graph.StreamEvent
import org.llm4s.agent.guardrails.InputGuardrail
import org.llm4s.error.{ RateLimitError, ValidationError }
import org.llm4s.javaapi.{ AgentStream, AgentStreamListener, JAgent, JMessage, LlmErrorKind, LlmException, LlmResult }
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
import java.util.concurrent.locks.LockSupport
import scala.jdk.CollectionConverters.*

class AgentStreamsSpec extends AnyFlatSpec with Matchers {

  private val Deadline = Duration.ofSeconds(DeadlineSeconds)

  private def recoverEventually(agent: JAgent, threadId: String): AgentStream = {
    val deadline                       = System.nanoTime() + Deadline.toNanos
    var recovered: Option[AgentStream] = None
    while (recovered.isEmpty && System.nanoTime() < deadline) {
      if (Thread.currentThread().isInterrupted) fail("interrupted while waiting to recover the agent turn")
      val attempt = agent.streamRecover(threadId, _ => ())
      if (attempt.isSuccess) recovered = Some(attempt.get())
      else {
        val error = attempt.getError()
        if (!error.isRetryable) fail(s"streamRecover failed with a non-retryable error: $error")
        val remaining = deadline - System.nanoTime()
        if (remaining > 0) LockSupport.parkNanos(math.min(TimeUnit.MILLISECONDS.toNanos(10), remaining))
      }
    }
    recovered.getOrElse(fail(s"streamRecover did not admit recovery for $threadId before the test deadline"))
  }

  // OneAtATime captures this thread inside hookOnNext; its only wait afterward is the emitter's demand park.
  private def waitingForDemand(thread: Thread): Boolean = thread != null && thread.getState == Thread.State.WAITING

  private def awaitDemandWait(thread: AtomicReference[Thread]): Boolean =
    awaitCondition(waitingForDemand(thread.get()))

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

    val subscriber = new BaseSubscriber[AgentTurnEvent] {
      override def hookOnSubscribe(value: Subscription): Unit = ()
    }
    val subscribeReturned = new CountDownLatch(1)
    val subscribeFailure  = new AtomicReference[Throwable]()
    val subscribeThread   = new AtomicReference[Thread]()
    try {
      model.parked.await(DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
      subscribeThread.set(Thread.ofPlatform().start { () =>
        try AgentStreams.toFlux(agent, "reactor-startup-race", "second", history).subscribe(subscriber)
        catch { case error: Throwable => subscribeFailure.set(error) }
        finally subscribeReturned.countDown()
      })
      subscribeReturned.await(DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
      startEntered.await(DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
      subscriber.isDisposed shouldBe false
      subscriber.dispose()
      subscriber.isDisposed shouldBe true
      releaseStart.countDown()
      subscribeThread.get().join(Duration.ofSeconds(DeadlineSeconds)) shouldBe true
      subscriber.isDisposed shouldBe true
      subscribeFailure.get() shouldBe null
    } finally {
      releaseStart.countDown()
      Option(subscribeThread.get()).foreach(_.join(Duration.ofSeconds(DeadlineSeconds)) shouldBe true)
      first.cancel()
    }
  }

  it should "run input guardrails away from the subscribing thread" in {
    val entered           = new CountDownLatch(1)
    val release           = new CountDownLatch(1)
    val returned          = new CountDownLatch(1)
    val done              = new CountDownLatch(1)
    val guardrailThread   = new AtomicReference[Thread]()
    val subscribingThread = new AtomicReference[Thread]()
    val subscribeFailure  = new AtomicReference[Throwable]()
    val failure           = new AtomicReference[Throwable]()
    val events            = new AtomicReference[java.util.List[AgentTurnEvent]]()
    val guardrail = new InputGuardrail {
      override def validate(value: String): Result[String] = {
        guardrailThread.set(Thread.currentThread())
        entered.countDown()
        release.await(DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
        Right(value)
      }
      override val name: String = "blocking-test-guardrail"
    }
    val agent = jAgentOf(answering("answer"))(_.withInputGuardrails(guardrail))
    val thread = Thread.ofPlatform().start { () =>
      subscribingThread.set(Thread.currentThread())
      try
        AgentStreams
          .toFlux(agent, "reactor-guardrail-thread", "question")
          .collectList()
          .subscribe(
            value => { events.set(value); () },
            error => { failure.set(error); done.countDown() },
            () => done.countDown()
          )
      catch { case error: Throwable => subscribeFailure.set(error) }
      finally returned.countDown()
    }
    try {
      entered.await(DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
      returned.await(DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
      subscribeFailure.get() shouldBe null
      (guardrailThread.get() eq subscribingThread.get()) shouldBe false
      done.getCount shouldBe 1
    } finally {
      release.countDown()
      thread.join(Duration.ofSeconds(DeadlineSeconds)) shouldBe true
    }
    done.await(DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
    failure.get() shouldBe null
    events.get().asScala.last shouldBe a[AgentTurnEvent.Complete]
  }

  it should "dispose before the scheduled source starts" in {
    val agent         = jAgentOf(answering("answer"))()
    val subscribed    = new CountDownLatch(1)
    val release       = new CountDownLatch(1)
    val returned      = new CountDownLatch(1)
    val threadFailure = new AtomicReference[Throwable]()
    val subscriber = new BaseSubscriber[AgentTurnEvent] {
      override def hookOnSubscribe(value: Subscription): Unit = {
        subscribed.countDown()
        release.await(DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
        dispose()
      }
    }
    val thread = Thread.ofPlatform().start { () =>
      try AgentStreams.toFlux(agent, "reactor-cancel-before-start", "question").subscribe(subscriber)
      catch { case error: Throwable => threadFailure.set(error) }
      finally returned.countDown()
    }
    try subscribed.await(DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
    finally {
      release.countDown()
      thread.join(Duration.ofSeconds(DeadlineSeconds)) shouldBe true
    }
    returned.await(DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
    threadFailure.get() shouldBe null
    subscriber.isDisposed shouldBe true
  }

  it should "skip source startup when its sink is already cancelled" in {
    val starts = new AtomicInteger(0)
    val agent  = jAgentOf(answering("answer"))()
    val source = AgentStreams.createSource(
      agent,
      (_: JAgent, _: AgentStreamListener) => {
        starts.incrementAndGet()
        LlmResult.failure(ValidationError.required("unused startup"))
      }
    )
    val subscriber = new BaseSubscriber[AgentTurnEvent] {
      override def hookOnSubscribe(value: Subscription): Unit = dispose()
    }

    source.subscribe(subscriber)

    subscriber.isDisposed shouldBe true
    starts.get() shouldBe 0
  }

  it should "suppress startup failure when cancellation wins while source startup is blocked" in {
    val entered  = new CountDownLatch(1)
    val release  = new CountDownLatch(1)
    val returned = new CountDownLatch(1)
    val failure  = new AtomicReference[Throwable]()
    val agent    = jAgentOf(answering("answer"))()
    val source = AgentStreams.createSource(
      agent,
      (_: JAgent, _: AgentStreamListener) => {
        entered.countDown()
        release.await(DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
        LlmResult.failure(ValidationError.required("controlled startup failure"))
      }
    )
    val subscriber = new BaseSubscriber[AgentTurnEvent] {
      override def hookOnSubscribe(value: Subscription): Unit = ()
      override def hookOnError(error: Throwable): Unit        = failure.set(error)
    }
    val sourceThread = Thread.ofPlatform().start { () =>
      try source.subscribe(subscriber)
      catch { case error: Throwable => failure.compareAndSet(null, error): Unit }
      finally returned.countDown()
    }
    try {
      entered.await(DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
      subscriber.dispose()
      release.countDown()
      returned.await(DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
      failure.get() shouldBe null
      subscriber.isDisposed shouldBe true
    } finally {
      release.countDown()
      subscriber.dispose()
      sourceThread.join(Duration.ofSeconds(DeadlineSeconds)) shouldBe true
    }
  }

  it should "signal cancellation when an interrupted completion cannot be delivered" in {
    val listener = new AtomicReference[AgentStreamListener]()
    val failed   = new CountDownLatch(1)
    val events   = new CopyOnWriteArrayList[AgentTurnEvent]()
    val failure  = new AtomicReference[Throwable]()
    val agent    = jAgentOf(answering("answer"))()
    val result   = agent.run("question").get()
    val source = AgentStreams.createSource(
      agent,
      (_: JAgent, value: AgentStreamListener) => {
        listener.set(value)
        LlmResult.success(null)
      }
    )
    val subscriber = new BaseSubscriber[AgentTurnEvent] {
      override def hookOnSubscribe(value: Subscription): Unit = request(Long.MaxValue)
      override def hookOnNext(event: AgentTurnEvent): Unit    = { events.add(event); () }
      override def hookOnError(error: Throwable): Unit        = { failure.set(error); failed.countDown() }
    }
    source.subscribe(subscriber)
    val callbackFailure = new AtomicReference[Throwable]()
    val callbackThread = Thread.ofPlatform().start { () =>
      Thread.currentThread().interrupt()
      try listener.get().onComplete(result)
      catch { case error: Throwable => callbackFailure.set(error) }
    }
    try {
      failed.await(DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
      failure.get() shouldBe a[LlmException]
      failure.get().asInstanceOf[LlmException].getKind shouldBe LlmErrorKind.CANCELLED
      events shouldBe empty
      callbackThread.join(Duration.ofSeconds(DeadlineSeconds)) shouldBe true
      callbackFailure.get() shouldBe null
    } finally {
      subscriber.dispose()
      callbackThread.join(Duration.ofSeconds(DeadlineSeconds)) shouldBe true
    }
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
    recoverEventually(agent, "reactor-cancel").await().get().answer().orElse("") shouldBe "recovered"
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
        onChunk(StreamedChunk(id = "c0", contentDelta = Some("Hello")))
        onChunk(StreamedChunk(id = "c1", contentDelta = Some(" world")))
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
    try {
      subscriber.eventsDelivered.await(DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
      awaitDemandWait(subscriber.deliveryThread) shouldBe true
      subscriber.done.getCount shouldBe 1
      subscriber.events.asScala.last shouldBe a[AgentTurnEvent.Event]
      subscriber.more()
      subscriber.done.await(DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
      subscriber.events.asScala.last shouldBe a[AgentTurnEvent.Complete]
      subscriber.events.asScala.count(_.isInstanceOf[AgentTurnEvent.Complete]) shouldBe 1
      val adapted = subscriber.events.asScala.collect { case e: AgentTurnEvent.Event => e.event }.toVector
      adapted.map(eventShape) shouldBe reference.asScala.toVector.map(eventShape)
      val durableSeqs = adapted.collect { case StreamEvent.Durable(record) => record.seq }
      durableSeqs should not be empty
      durableSeqs shouldBe durableSeqs.sorted
      adapted.count {
        case StreamEvent.Live(live) if live.name == AgentEvents.TextDelta.name => true; case _ => false
      } shouldBe 2
      adapted.collect {
        case StreamEvent.Live(live) if live.name == AgentEvents.TextDelta.name => live.payload("text").str
      } shouldBe
        List("Hello", " world")
      adapted.collect { case StreamEvent.LiveGap(count) => count } shouldBe empty
      subscriber.done.getCount shouldBe 0
    } finally subscriber.dispose()
  }

  it should "wake a demand wait on disposal and permit recovery" in {
    val model      = parksOnce(deltas = 1)
    val agent      = jAgentOf(model.client)(_.withStreaming())
    val subscriber = new OneAtATime(1)
    AgentStreams.toFlux(agent, "reactor-dispose", "question").subscribe(subscriber)
    try {
      model.parked.await(DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
      subscriber.firstEvent.await(DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
      awaitDemandWait(subscriber.deliveryThread) shouldBe true
      subscriber.dispose()
      model.unparked.await(DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
      recoverEventually(agent, "reactor-dispose").await().get().answer().orElse("") shouldBe "recovered"
    } finally subscriber.dispose()
  }

  it should "return from disposal without waiting for the agent run to end" in {
    val linger = new CountDownLatch(1)
    val model  = parksOnce(deltas = 1, linger = linger)
    val agent  = jAgentOf(model.client)(_.withStreaming())
    val subscriber = new BaseSubscriber[AgentTurnEvent] {
      override def hookOnSubscribe(subscription: Subscription): Unit = ()
    }
    AgentStreams.toFlux(agent, "reactor-nonblocking-cancel", "question").subscribe(subscriber)
    try {
      model.parked.await(DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
      val cancelReturned = new CountDownLatch(1)
      val cancelFailure  = new AtomicReference[Throwable]()
      val cancelThread = Thread.ofPlatform().start { () =>
        try subscriber.dispose()
        catch { case error: Throwable => cancelFailure.set(error) }
        finally cancelReturned.countDown()
      }
      try {
        model.unparked.await(DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
        cancelReturned.await(2, TimeUnit.SECONDS) shouldBe true
        cancelFailure.get() shouldBe null
        linger.getCount shouldBe 1
      } finally {
        linger.countDown()
        cancelThread.join(Duration.ofSeconds(DeadlineSeconds)) shouldBe true
      }
      subscriber.isDisposed shouldBe true
      recoverEventually(agent, "reactor-nonblocking-cancel").await().get().answer().orElse("") shouldBe "recovered"
    } finally {
      linger.countDown()
      subscriber.dispose()
    }
  }

  it should "report cancellation when the delivery thread is interrupted while awaiting final demand" in {
    val agent      = jAgentOf(answering("answer"))()
    val subscriber = new OneAtATime(1)
    AgentStreams.toFlux(agent, "reactor-interrupt", "question").subscribe(subscriber)
    try {
      subscriber.firstEvent.await(DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
      awaitDemandWait(subscriber.deliveryThread) shouldBe true
      subscriber.deliveryThread.get().interrupt()
      subscriber.failed.await(DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
      subscriber.failure.get() shouldBe a[LlmException]
      subscriber.failure.get().asInstanceOf[LlmException].getKind shouldBe LlmErrorKind.CANCELLED
      subscriber.events.size() shouldBe 1
      subscriber.done.getCount shouldBe 1
    } finally subscriber.dispose()
  }

  final private class OneAtATime(eventCount: Int) extends BaseSubscriber[AgentTurnEvent] {
    val events          = new CopyOnWriteArrayList[AgentTurnEvent]()
    val eventsDelivered = new CountDownLatch(1)
    val firstEvent      = new CountDownLatch(1)
    val done            = new CountDownLatch(1)
    val failed          = new CountDownLatch(1)
    val failure         = new AtomicReference[Throwable]()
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

    private def requestOne(): Unit = request(1)
  }

  private def eventShape(event: StreamEvent): String = event match {
    case StreamEvent.Durable(record)        => s"durable:${record.seq}:${record.event.productPrefix}"
    case StreamEvent.Live(live)             => s"live:${live.name}:${live.version}:${live.payload}"
    case StreamEvent.LiveGap(count)         => s"gap:$count"
    case StreamEvent.Nested(_, nested)      => s"nested:${eventShape(nested)}"
    case StreamEvent.Disconnected(seq, why) => s"disconnected:$seq:${why.productPrefix}"
  }
}
