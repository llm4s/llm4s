package org.llm4s.agent.agui

import org.llm4s.agent.*
import org.llm4s.agent.AgentFixture.built
import org.llm4s.agent.SpecTools.{ call, calling }
import org.llm4s.agent.agui.AguiEvent.*
import org.llm4s.agent.agui.AguiRunSpec.{ deploy, stateOf, Seen, StreamingClient }
import org.llm4s.agent.graph.*
import org.llm4s.agent.graph.middleware.ApprovalMiddleware
import org.llm4s.agent.graph.toolloop.LoopKeys
import org.llm4s.agent.guardrails.OutputGuardrail
import org.llm4s.agent.service.*
import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.*
import org.llm4s.testutil.TestTimeLimit
import org.llm4s.types.Result
import org.scalatest.{ BeforeAndAfterEach, EitherValues, OptionValues }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.{ ConcurrentLinkedQueue, CopyOnWriteArrayList }
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/**
 * Slice U4 of #2451: the queued-run follow mode, `AguiRun.follow` (design, settled point 1 and decision 6). A queued
 * run, executed by a worker over its own runtime, is followed by an agent over another runtime on the same store, as
 * another instance would: durable fidelity only, so no text, reasoning or tool call events, then the closing
 * `MESSAGES_SNAPSHOT` and terminal event from the entry's closing checkpoint. The expected values come from the design.
 */
class AguiFollowSpec
    extends AnyFlatSpec
    with TestTimeLimit
    with Matchers
    with EitherValues
    with OptionValues
    with BeforeAndAfterEach {

  private val workers = new ConcurrentLinkedQueue[AgentWorker]()

  override def afterEach(): Unit = {
    workers.asScala.foreach(_.shutdown())
    workers.clear()
  }

  private val queueSettings = RunQueueSettings(lease = LeasePolicy(ttl = 2.seconds, renewEvery = 200.millis))

  /** A store, a worker's agent over one runtime, and a follower's agent over another: two instances. */
  final private class Instances(build: AgentBuilder => AgentBuilder, client: () => LLMClient, startWorker: Boolean) {
    val store = new InMemoryCheckpointer()
    private def agent(): Agent =
      built(build(Agent.builder("assistant", client()).withRuntime(new GraphRuntime(store))))
    val worker: AgentWorker =
      AgentWorker(
        store.runQueue,
        store,
        Seq(QueuedAgent(agent())),
        WorkerSettings(pollInterval = 20.millis, sweepEvery = None, drainGrace = 2.seconds),
        queueSettings
      ).value
    workers.add(worker)
    if startWorker then worker.start()
    val follower: Agent         = agent()
    val submitter: RunSubmitter = new RunSubmitter(store.runQueue, store, queueSettings)

    def submit(thread: String, query: String, tenant: Option[TenantId] = None): EntryId =
      submitter.submit(ThreadId(thread), follower.id, QueuedInput.query(query), tenant).value.entryId

    def follow(
      entry: EntryId,
      scope: AguiScope = AguiScope.Unscoped,
      options: AguiOptions = AguiOptions.default
    ): Vector[AguiEvent] = {
      val seen = new Seen
      AguiRun.follow(follower, submitter, entry, scope, options, pageSize = 2, pageWait = 200.millis)(seen.emit).value
      checked(seen.all)
    }
  }

  private def streamingTool(replies: Completion*): Instances =
    new Instances(
      _.withToolSet(SpecTools.set(deploy(new CopyOnWriteArrayList[String]()))).withStreaming(),
      () => new StreamingClient(ScriptedLLMClient.of(replies*)),
      startWorker = true
    )

  /** Answers the n-th reply for a conversation holding n tool results, then "ok": the same on every instance. */
  final private class ByToolResults(replies: Completion*) extends LLMClient {
    override def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] =
      Right(
        replies.lift(conversation.messages.count(_.isInstanceOf[ToolMessage])).getOrElse(CompletionFixture.simple("ok"))
      )
    override def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] = complete(conversation, options)
    override def contextWindow: Int     = 128000
    override def reserveCompletion: Int = 4096
  }

  private def checked(events: Vector[AguiEvent]): Vector[AguiEvent] = {
    withClue(events.map(_.eventType)) {
      events.flatMap(e => AguiSchema.errors(e.toJson)) shouldBe empty
      AguiOrdering.violations(events, Set.empty) shouldBe empty
    }
    events
  }

  private def contentTypes(events: Vector[AguiEvent]): Vector[String] =
    events.map(_.eventType).filter(t => t.startsWith("TEXT_") || t.startsWith("TOOL_CALL") || t.startsWith("REASONING"))

  private def texts(events: Vector[AguiEvent]): Vector[(String, String)] =
    events
      .collect { case MessagesSnapshot(ms) => ms }
      .lastOption
      .getOrElse(fail("no MESSAGES_SNAPSHOT"))
      .map(m => m("role").str -> m.value.get("content").map(_.str).getOrElse(""))

  "AguiRun.follow" should "follow a queued run another runtime executes: no content events, the snapshot, then RUN_FINISHED" in {
    val instances = streamingTool(calling(call("c1", "deploy", "a")), CompletionFixture.simple("Deployed it"))
    val entry     = instances.submit("f-done", "deploy a")
    val events    = instances.follow(entry)

    events.head shouldBe RunStarted("f-done", entry.value.toString, None)
    contentTypes(events) shouldBe empty
    texts(events).map(_._1) shouldBe Vector("user", "assistant", "tool", "assistant")
    (texts(events).head, texts(events).last) shouldBe (("user" -> "deploy a"), ("assistant" -> "Deployed it"))
    events.init.last shouldBe a[MessagesSnapshot]
    events.last match {
      case RunFinished(thread, run, result, AguiOutcome.Success, _) =>
        (thread, run, result) shouldBe (("f-done", entry.value.toString, Some(ujson.Str("Deployed it"))))
      case other => fail(s"expected RUN_FINISHED, got $other")
    }
  }

  it should "end a queued run that suspends on an approval with the interrupt outcome, state {} first" in {
    val instances = new Instances(
      _.withToolSet(SpecTools.set(deploy(new CopyOnWriteArrayList[String]())))
        .withMiddleware(new ApprovalMiddleware(_ => Some("review"))),
      () => ScriptedLLMClient.of(calling(call("c1", "deploy", "prod")), CompletionFixture.simple("ok")),
      startWorker = true
    )
    val events = instances.follow(instances.submit("f-approval", "deploy prod"))

    contentTypes(events) shouldBe empty
    events.takeRight(3).map(_.eventType) shouldBe Vector("STATE_SNAPSHOT", "MESSAGES_SNAPSHOT", "RUN_FINISHED")
    events.takeRight(3).head shouldBe StateSnapshot(ujson.Obj())
    events.last match {
      case RunFinished(_, _, None, AguiOutcome.Interrupt(Vector(interrupt)), _) =>
        interrupt.reason shouldBe "tool_call"
        interrupt.toolCallId shouldBe Some("c1")
        interrupt.message shouldBe Some("review")
      case other => fail(s"expected one interrupt, got $other")
    }
  }

  it should "end a suspended entry whose thread a later turn resumed with RUN_ERROR llm4s:superseded" in {
    val instances = new Instances(
      _.withToolSet(SpecTools.set(deploy(new CopyOnWriteArrayList[String]())))
        .withMiddleware(new ApprovalMiddleware(_ => Some("review"))),
      () => new ByToolResults(calling(call("c1", "deploy", "prod")), calling(call("c2", "deploy", "again"))),
      startWorker = true
    )
    val entry = instances.submit("f-moved", "deploy prod")
    val first = instances.follow(entry)
    val c1    = first.last.asInstanceOf[RunFinished].outcome.asInstanceOf[AguiOutcome.Interrupt].interrupts.head
    // the client resumes the thread in-process: the follower's model then asks for c2, which waits too
    val resume = AguiRunSpec.resuming(
      "f-moved",
      AguiRunSpec.answer(c1.id, AguiRunSpec.resolved(ujson.Obj("approved" -> true)))
    )
    val seen = new Seen
    AguiRun.stream(instances.follower, AguiInput.parse(resume).value, AguiScope.Unscoped)(seen.emit)
    seen.all.last.asInstanceOf[RunFinished].outcome shouldBe a[AguiOutcome.Interrupt]

    // following the first entry again: its own interrupt was answered by the later turn, so it is not offered, c2 is
    // not its, and the run did not fail: a code that says so (#3855 review)
    val again = instances.follow(entry)
    again.last shouldBe RunError("a later turn answered some or all of its interrupts", Some("llm4s:superseded"))
    AguiMapper.Codes.Superseded shouldBe "llm4s:superseded"
    again.exists(_.isInstanceOf[MessagesSnapshot]) shouldBe false
    (again.mkString should not).include("c2")
  }

  it should "send the calls of an entry that ends waiting on the client's own tools, and name them pending" in {
    import AguiClientToolsSpec.{ approveAll, outcome, pick, pickCall, shownCalls, withTools }
    val instances = new Instances(
      _.withClientToolSupport().withMiddleware(approveAll),
      () => new ByToolResults(calling(pickCall("c1"))),
      startWorker = true
    )
    // the page that declares the tool gets an approval; a reviewer answers it through the queue
    val seen    = new Seen
    val options = AguiOptions.default.withClientTools(ClientToolPolicy.strict)
    val first   = AguiInput.parse(withTools(AguiRunSpec.input("f-client"), pick)).value
    AguiRun.stream(instances.follower, first, AguiScope.Unscoped, options)(seen.emit)
    val approval = instances.follower.pending(ThreadId("f-client")).value.value.approvals.head._1
    val approve = upickle.default.writeJs[org.llm4s.agent.graph.toolloop.ApprovalDecision](
      org.llm4s.agent.graph.toolloop.ApprovalDecision.Approve
    )
    val entry = instances.submitter
      .submit(ThreadId("f-client"), instances.follower.id, QueuedInput.Resume(Map(approval -> approve)), None)
      .value
      .entryId
    val events = instances.follow(entry)
    // by the id a request on the thread knows it by, and not the model's
    val waiting = instances.follower.pending(ThreadId("f-client")).value.value.clientCalls.head._2
    val id      = AguiMessages.clientId(ThreadId("f-client"), waiting.assistantMessageId, ToolCallId("c1"))
    AguiRunSpec.starts(events) shouldBe Vector(id)
    outcome(events) shouldBe ujson.Obj("type" -> "success", "pendingToolCallIds" -> ujson.Arr(id))
    shownCalls(events) shouldBe Vector(id)
  }

  /** An approval instance whose model asks `first` with no tool results, then `second` with one, then "ok". */
  private def approving(first: Completion, second: Completion): Instances =
    new Instances(
      _.withToolSet(SpecTools.set(deploy(new CopyOnWriteArrayList[String]())))
        .withMiddleware(new ApprovalMiddleware(_ => Some("review"))),
      () => new ByToolResults(first, second),
      startWorker = true
    )

  private def closingOf(instances: Instances, entry: EntryId): String =
    instances.submitter.entry(None, entry).value.outcome match {
      case Some(EntryOutcome.Done(Some(id), Some(CheckpointStatus.Suspended))) => id
      case other => fail(s"expected a suspended entry naming its checkpoint, got $other")
    }

  it should "offer a suspended entry's interrupts after a state update that kept them" in {
    val instances = approving(calling(call("c1", "deploy", "prod")), calling(call("c2", "deploy", "again")))
    val entry     = instances.submit("f-updated", "deploy prod")
    val first     = instances.follow(entry).last.asInstanceOf[RunFinished].outcome
    val closing   = closingOf(instances, entry)
    // a state update on the suspended thread: a new latest checkpoint, still Suspended on the same parked interrupt
    val thread = ThreadId("f-updated")
    val updated = instances.follower.runtime
      .updateState(thread, instances.follower.loop.graph, closing, StateUpdate.update(LoopKeys.usage, UsageSummary()))
      .value
    updated.id should not be closing
    updated.status shouldBe CheckpointStatus.Suspended

    // nothing answered the interrupt: it is offered again, not reported as failed or superseded
    val again = instances.follow(entry)
    again.last shouldBe a[RunFinished]
    again.last.asInstanceOf[RunFinished].outcome shouldBe first
    first.asInstanceOf[AguiOutcome.Interrupt].interrupts.map(_.toolCallId) shouldBe Vector(Some("c1"))
  }

  it should "end an entry with RUN_ERROR llm4s:superseded after a partial resume, though one interrupt is pending" in {
    // today's behaviour, pinned: a non-AG-UI caller answers one of the two interrupts; the other stays pending, but
    // the latest checkpoint no longer holds the entry's parked continuations, so it reads as superseded
    val instances =
      approving(calling(call("c1", "deploy", "a"), call("c2", "deploy", "b")), CompletionFixture.simple("ok"))
    val entry  = instances.submit("f-partial", "deploy both")
    val thread = ThreadId("f-partial")
    val both   = instances.follow(entry).last.asInstanceOf[RunFinished].outcome.asInstanceOf[AguiOutcome.Interrupt]
    both.interrupts.map(_.toolCallId) shouldBe Vector(Some("c1"), Some("c2"))
    val (answered, left) = (both.interrupts.head.id, both.interrupts(1).id)
    val approve = upickle.default.writeJs[org.llm4s.agent.graph.toolloop.ApprovalDecision](
      org.llm4s.agent.graph.toolloop.ApprovalDecision.Approve
    )
    instances.follower
      .resume(thread, Map(InterruptId(answered) -> approve))
      .value
      .status shouldBe a[AgentStatus.Suspended]
    val pending = instances.follower.pending(thread).value.value
    pending.approvals.map(_._1.value) shouldBe Vector(left)

    val again = instances.follow(entry)
    again.last shouldBe RunError(AguiMapper.SupersededMessage, Some(AguiMapper.Codes.Superseded))

    // the entry's own interrupt still pending is one of its own (`AguiFollow.own` keeps it), the answered one is not
    val closing = instances.follower.runtime.checkpoint(thread, closingOf(instances, entry)).value
    AguiFollow.own(pending, closing).value.approvals.map(_._1.value) shouldBe Vector(left)
  }

  it should "offer, through AguiFollow.own, only the interrupts the entry's closing checkpoint parked" in {
    val instances = approving(calling(call("c1", "deploy", "prod")), calling(call("c2", "deploy", "again")))
    val entry     = instances.submit("f-own", "deploy prod")
    val c1        = instances.follow(entry).last.asInstanceOf[RunFinished].outcome.asInstanceOf[AguiOutcome.Interrupt]
    val thread    = ThreadId("f-own")
    val closing   = instances.follower.runtime.checkpoint(thread, closingOf(instances, entry)).value
    val own       = instances.follower.pending(thread).value.value
    AguiFollow.own(own, closing).value shouldBe own

    // a later turn's interrupts, as `pending` would give them had a resume committed between the two reads
    val resume = AguiRunSpec.resuming(
      "f-own",
      AguiRunSpec.answer(c1.interrupts.head.id, AguiRunSpec.resolved(ujson.Obj("approved" -> true)))
    )
    val seen = new Seen
    AguiRun.stream(instances.follower, AguiInput.parse(resume).value, AguiScope.Unscoped)(seen.emit)
    val later = instances.follower.pending(thread).value.value
    later.approvals.map(_._2.call.id.asString) shouldBe Vector("c2")
    AguiFollow.own(later, closing) shouldBe None
    // a delegated interrupt's composite id belongs to the parent interrupt it goes through
    val parked    = closing.snapshot.parked.head.interruptId
    val composite = org.llm4s.agent.delegation.DelegatedAnswers.composite(InterruptId(parked), InterruptId("x"))
    AguiFollow.owns(composite, closing) shouldBe true
    AguiFollow.owns(InterruptId("other~x"), closing) shouldBe false
  }

  it should "end with RUN_ERROR llm4s:failed, not llm4s:superseded, when the thread cannot be read to check" in {
    val instances = new Instances(
      _.withToolSet(SpecTools.set(deploy(new CopyOnWriteArrayList[String]())))
        .withMiddleware(new ApprovalMiddleware(_ => Some("review"))),
      () => new ByToolResults(calling(call("c1", "deploy", "prod")), calling(call("c2", "deploy", "again"))),
      startWorker = true
    )
    val entry = instances.submit("f-moved-unread", "deploy prod")
    val c1    = instances.follow(entry).last.asInstanceOf[RunFinished].outcome.asInstanceOf[AguiOutcome.Interrupt]
    val resume = AguiRunSpec.resuming(
      "f-moved-unread",
      AguiRunSpec.answer(c1.interrupts.head.id, AguiRunSpec.resolved(ujson.Obj("approved" -> true)))
    )
    val seen = new Seen
    AguiRun.stream(instances.follower, AguiInput.parse(resume).value, AguiScope.Unscoped)(seen.emit)
    seen.all.last shouldBe a[RunFinished]

    // the thread was resumed, but a follower whose store fails to read its history cannot know that: a store error
    val failing = new FailingHistory(instances.store)
    val follower = built(
      Agent
        .builder("assistant", new ByToolResults())
        .withToolSet(SpecTools.set(deploy(new CopyOnWriteArrayList[String]())))
        .withMiddleware(new ApprovalMiddleware(_ => Some("review")))
        .withRuntime(new GraphRuntime(failing))
    )
    val following = new Seen
    AguiRun
      .follow(follower, instances.submitter, entry, AguiScope.Unscoped, pageSize = 2, pageWait = 200.millis)(
        following.emit
      )
      .value
    failing.reads should be >= 1
    val events = checked(following.all)
    events.last shouldBe RunError(AguiMapper.FailedMessage, Some(AguiMapper.Codes.Failed))
  }

  it should "end an entry cancelled before any worker takes it with RUN_FINISHED cancelled" in {
    val queued = new Instances(identity, () => ScriptedLLMClient.of(CompletionFixture.simple("never")), false)
    val entry  = queued.submit("f-cancel", "go")
    queued.submitter.cancel(None, CancelTarget.Entry(entry)).value
    val events = queued.follow(entry)
    events.map(_.eventType) shouldBe Vector("RUN_STARTED", "RUN_FINISHED")
    events.last.asInstanceOf[RunFinished].outcome shouldBe AguiOutcome.Cancelled
  }

  it should "refuse another tenant's entry with Left and emit nothing" in {
    val instances = new Instances(identity, () => ScriptedLLMClient.of(CompletionFixture.simple("x")), false)
    val entry     = instances.submit("f-tenant", "mine", Some(TenantId("a")))
    val seen      = new Seen
    val other     = AguiScope.Tenant(TenantId("b"), Principal("p"))
    AguiRun
      .follow(instances.follower, instances.submitter, entry, other, pageWait = 100.millis)(seen.emit)
      .isLeft shouldBe
      true
    seen.all shouldBe empty
    // the owner follows it under its own tenant
    instances.worker.start()
    val own = instances.follow(entry, AguiScope.Tenant(TenantId("a"), Principal("p")))
    own.last shouldBe a[RunFinished]
  }

  it should "stop following when the client goes, and leave the run to the queue" in {
    val instances = new Instances(identity, () => ScriptedLLMClient.of(CompletionFixture.simple("still ran")), false)
    val entry     = instances.submit("f-gone", "go")
    var calls     = 0
    AguiRun
      .follow(instances.follower, instances.submitter, entry, AguiScope.Unscoped, pageWait = 100.millis) { _ =>
        calls += 1
        throw new java.io.IOException("the client went away")
      }
      .value
    calls shouldBe 1
    instances.worker.start()
    val closed = instances.submitter.await(None, entry, 10.seconds).value
    closed.outcome.value shouldBe a[EntryOutcome.Done]
  }

  it should "stop following with one RUN_ERROR when the caller is interrupted, the run left open" in {
    val instances = new Instances(identity, () => ScriptedLLMClient.of(CompletionFixture.simple("x")), false)
    val entry     = instances.submit("f-interrupt", "go")
    val seen      = new Seen
    var flagged   = false
    val caller = Thread.ofPlatform().start { () =>
      AguiRun.follow(instances.follower, instances.submitter, entry, AguiScope.Unscoped, pageWait = 30.seconds)(
        seen.emit
      ): Unit
      flagged = Thread.currentThread().isInterrupted
    }
    while !seen.all.exists(_.isInstanceOf[RunStarted]) do Thread.sleep(10)
    caller.interrupt()
    caller.join(10000)
    caller.isAlive shouldBe false
    flagged shouldBe true
    checked(seen.all).map(_.eventType) shouldBe Vector("RUN_STARTED", "RUN_ERROR")
    seen.all.last shouldBe RunError("following the run stopped; the run goes on", Some(AguiMapper.Codes.Failed))
    instances.submitter.entry(None, entry).value.outcome shouldBe None
  }

  it should "end a turn an output guardrail blocks with RUN_ERROR llm4s:blocked, its answer in no event" in {
    val refuses = new OutputGuardrail {
      val name: String                            = "NoSecrets"
      def validate(value: String): Result[String] = Left(ValidationError.invalid("output", "no secrets"))
    }
    val instances = new Instances(
      _.withOutputGuardrails(refuses),
      () => ScriptedLLMClient.of(CompletionFixture.simple("the secret")),
      startWorker = true
    )
    val events = instances.follow(instances.submit("f-blocked", "tell me"))
    events.foreach(e => (ujson.write(e.toJson) should not).include("the secret"))
    events.last shouldBe RunError("the turn was blocked by guardrail 'NoSecrets'", Some(AguiMapper.Codes.Blocked))
  }

  it should "with a state view, send state events that end at the view of the closing checkpoint" in {
    val counting = AguiStateView { c =>
      val n = c.snapshot.state.get("messages").fold(0)(_.value.arr.size)
      Right(Some(ujson.Obj("messages" -> n, "note" -> "how many messages the thread holds")))
    }
    val instances = streamingTool(calling(call("c1", "deploy", "a")), CompletionFixture.simple("Deployed it"))
    val entry     = instances.submit("f-state", "deploy a")
    val events    = instances.follow(entry, options = AguiOptions.default.withStateView(counting))
    events.count(_.isInstanceOf[StateSnapshot]) should be >= 1
    val closing = instances.follower.runtime.history(ThreadId("f-state"), limit = 1).value.head
    stateOf(events) shouldBe counting.view(closing).value.value
    stateOf(events)("messages").num shouldBe 4
  }

  it should "count a client that left as client_gone, not as an error" in {
    val instances = new Instances(identity, () => ScriptedLLMClient.of(CompletionFixture.simple("x")), false)
    def follow(emit: AguiEvent => Unit, interrupt: Boolean): org.llm4s.agent.metrics.RecordingMetrics = {
      val metrics = new org.llm4s.agent.metrics.RecordingMetrics
      val entry   = instances.submit(s"f-gone-count-${java.util.UUID.randomUUID()}", "go")
      val options = AguiOptions.default.withMetrics(metrics)
      val caller = Thread.ofPlatform().start { () =>
        AguiRun
          .follow(instances.follower, instances.submitter, entry, AguiScope.Unscoped, options, pageWait = 30.seconds)(
            emit
          ): Unit
      }
      if interrupt then
        // the keep-alive's signal: the caller is interrupted, and the RUN_ERROR it then writes fails
        while caller.getState != Thread.State.TIMED_WAITING && caller.getState != Thread.State.WAITING do
          Thread.sleep(10)
        caller.interrupt()
      caller.join(10000)
      caller.isAlive shouldBe false
      metrics
    }
    val atOnce = follow(_ => throw new java.io.IOException("gone"), interrupt = false)
    val viaKeepAlive = follow(
      {
        case _: RunStarted => ()
        case _             => throw new java.io.IOException("gone")
      },
      interrupt = true
    )
    Seq(atOnce, viaKeepAlive).foreach { metrics =>
      metrics.series(AguiMetrics.Runs) shouldBe Map(Vector("assistant", "client_gone") -> 1.0)
      metrics.series(AguiMetrics.Errors) shouldBe empty
    }
  }

  it should "follow a second turn on a thread whose event log was compacted" in {
    val instances = new Instances(identity, () => new ByToolResults(), startWorker = true)
    val first     = instances.submit("f-compacted", "one")
    instances.follow(first).last shouldBe a[RunFinished]
    instances.store.compactEvents(ThreadId("f-compacted"), Long.MaxValue).value
    val second = instances.submit("f-compacted", "two")
    instances.follow(second).last shouldBe a[RunFinished]
  }

  /** A closed entry that called a tool, and its thread's whole log. */
  private def closed(thread: String): (Instances, EntryId, Vector[EventRecord]) = {
    val instances = streamingTool(calling(call("c1", "deploy", "a")), CompletionFixture.simple("Deployed it"))
    val entry     = instances.submit(thread, "deploy a")
    instances.submitter.await(None, entry, 10.seconds).value.isOpen shouldBe false
    (instances, entry, instances.store.eventsAfter(ThreadId(thread), 0L, 1000).value)
  }
  // the skipped events send nothing; the snapshot and the terminal event are the entry's, as with the whole log
  private def endedAsItDid(events: Vector[AguiEvent], entry: EntryId): Unit = {
    contentTypes(events) shouldBe empty
    texts(events).map(_._1) shouldBe Vector("user", "assistant", "tool", "assistant")
    (texts(events).head, texts(events).last) shouldBe (("user" -> "deploy a"), ("assistant" -> "Deployed it"))
    events.init.last shouldBe a[MessagesSnapshot]
    events.last match {
      case RunFinished(_, run, result, AguiOutcome.Success, _) =>
        (run, result) shouldBe ((entry.value.toString, Some(ujson.Str("Deployed it"))))
      case other => fail(s"expected RUN_FINISHED, got $other")
    }
  }
  private def customs(events: Vector[AguiEvent]): Int = events.count(_.isInstanceOf[Custom])

  /** How many CUSTOM events following a closed entry over its whole log gives. */
  private def customsOfWholeLog(): Int = {
    val (whole, wholeEntry, _) = closed("f-floor-whole")
    customs(whole.follow(wholeEntry))
  }

  it should "end an entry whose own early events were pruned before the client connected as it ended" in {
    val all = customsOfWholeLog()
    // before the client connects: a retention policy keeps the last two events, the entry's terminal among them
    val (before, beforeEntry, log) = closed("f-floor-before")
    log.size should be > 4
    before.store.prune(ThreadId("f-floor-before"), RetentionPolicy.keepAll.withMaxEvents(2)).value
    before.store.eventsAfter(ThreadId("f-floor-before"), 0L, 10).left.value shouldBe a[GraphError.ReplayUnavailable]
    val pruned = before.follow(beforeEntry)
    endedAsItDid(pruned, beforeEntry)
    customs(pruned) should be < all
  }

  it should "end an entry whose own early events are compacted away while it is followed as it ended" in {
    val all = customsOfWholeLog()
    // while it follows: after the first event is written, the log is compacted up to the entry's last two events
    val (during, duringEntry, events) = closed("f-floor-during")
    val seen                          = new Seen
    var compacted                     = false
    AguiRun
      .follow(during.follower, during.submitter, duringEntry, AguiScope.Unscoped, pageSize = 2, pageWait = 200.millis) {
        event =>
          seen.emit(event)
          if !compacted && event.isInstanceOf[Custom] then {
            compacted = true
            during.store.compactEvents(ThreadId("f-floor-during"), events(events.size - 2).seq).value
          }
      }
      .value
    compacted shouldBe true
    val followed = checked(seen.all)
    endedAsItDid(followed, duringEntry)
    customs(followed) should be < all
  }

  it should "end a completed entry whose closing checkpoint was pruned with RUN_FINISHED, no result, no snapshot" in {
    val instances = new Instances(identity, () => new ByToolResults(), startWorker = true)
    val first     = instances.submit("f-pruned-done", "one")
    instances.follow(first).last shouldBe a[RunFinished]
    val second = instances.submit("f-pruned-done", "two")
    instances.follow(second).last shouldBe a[RunFinished]
    instances.store.prune(ThreadId("f-pruned-done"), RetentionPolicy.keepAll.withMaxCheckpoints(1)).value
    val closing = instances.submitter.entry(None, first).value.outcome match {
      case Some(EntryOutcome.Done(Some(id), _)) => id
      case other                                => fail(s"expected a Done entry naming its checkpoint, got $other")
    }
    instances.follower.runtime.checkpoint(ThreadId("f-pruned-done"), closing).left.value shouldBe
      a[GraphError.CheckpointNotFound]

    // the queue says the run completed: never RUN_ERROR, and no snapshot, which with nothing to show would clear the
    // client's list; the answer cannot be read, so no result rather than a guess
    instances.follow(first) shouldBe Vector(
      RunStarted("f-pruned-done", first.value.toString, None),
      RunFinished("f-pruned-done", first.value.toString, None, AguiOutcome.Success, Vector.empty)
    )
  }

  it should "end a suspended entry whose closing checkpoint was pruned with RUN_ERROR llm4s:history_pruned" in {
    val instances = new Instances(
      _.withToolSet(SpecTools.set(deploy(new CopyOnWriteArrayList[String]())))
        .withMiddleware(new ApprovalMiddleware(_ => Some("review"))),
      () => new ByToolResults(calling(call("c1", "deploy", "prod")), calling(call("c2", "deploy", "again"))),
      startWorker = true
    )
    val entry = instances.submit("f-pruned-suspended", "deploy prod")
    val c1    = instances.follow(entry).last.asInstanceOf[RunFinished].outcome.asInstanceOf[AguiOutcome.Interrupt]
    // the thread is resumed, so its first checkpoint is no longer the latest, and a retention policy prunes it
    val resume = AguiRunSpec.resuming(
      "f-pruned-suspended",
      AguiRunSpec.answer(c1.interrupts.head.id, AguiRunSpec.resolved(ujson.Obj("approved" -> true)))
    )
    val seen = new Seen
    AguiRun.stream(instances.follower, AguiInput.parse(resume).value, AguiScope.Unscoped)(seen.emit)
    seen.all.last shouldBe a[RunFinished]
    instances.store.prune(ThreadId("f-pruned-suspended"), RetentionPolicy.keepAll.withMaxCheckpoints(1)).value
    instances.submitter.entry(None, entry).value.outcome shouldBe a[Some[?]]

    // the interrupt cannot be offered without its checkpoint, and the run did not fail: a code that says so
    val again = instances.follow(entry)
    again.map(_.eventType) shouldBe Vector("RUN_STARTED", "RUN_ERROR")
    again.last shouldBe RunError("the run's history was pruned", Some("llm4s:history_pruned"))
    AguiMapper.Codes.HistoryPruned shouldBe "llm4s:history_pruned"
    (again.mkString should not).include("c2")
  }

  it should "end a completed entry whose closing checkpoint cannot be read, though it is there, with RUN_ERROR" in {
    val instances = new Instances(identity, () => new ByToolResults(), startWorker = true)
    val entry     = instances.submit("f-unreadable", "one")
    instances.submitter.await(None, entry, 10.seconds).value.isOpen shouldBe false
    val closing = instances.submitter.entry(None, entry).value.outcome match {
      case Some(EntryOutcome.Done(Some(id), Some(CheckpointStatus.Completed))) => id
      case other => fail(s"expected a completed entry naming its checkpoint, got $other")
    }
    // a follower whose store fails to read that checkpoint: not pruned, so not reported as a completed run
    val failing  = new FailingRead(instances.store, closing)
    val follower = built(Agent.builder("assistant", new ByToolResults()).withRuntime(new GraphRuntime(failing)))
    val seen     = new Seen
    val metrics  = new org.llm4s.agent.metrics.RecordingMetrics
    val options  = AguiOptions.default.withMetrics(metrics)
    AguiRun
      .follow(follower, instances.submitter, entry, AguiScope.Unscoped, options, pageSize = 2, pageWait = 200.millis)(
        seen.emit
      )
      .value
    failing.reads should be >= 1
    val events = checked(seen.all)
    events.exists(_.isInstanceOf[RunFinished]) shouldBe false
    events.last shouldBe RunError(AguiMapper.FailedMessage, Some(AguiMapper.Codes.Failed))
    metrics.series(AguiMetrics.Runs) shouldBe Map(Vector("assistant", "error") -> 1.0)
    metrics.series(AguiMetrics.Errors) shouldBe Map(Vector("assistant", AguiMapper.Codes.Failed) -> 1.0)
  }

  it should "end with RUN_ERROR, not loop, when the store reports a floor at or below where following stands" in {
    val instances = new Instances(identity, () => new ByToolResults(), startWorker = true)
    val entry     = instances.submit("f-no-progress", "go")
    instances.submitter.await(None, entry, 10.seconds).value.isOpen shouldBe false
    val floored   = new FlooredAtNext(instances.store)
    val submitter = new RunSubmitter(instances.store.runQueue, floored, queueSettings)
    val seen      = new Seen
    AguiRun
      .follow(instances.follower, submitter, entry, AguiScope.Unscoped, pageSize = 2, pageWait = 200.millis)(seen.emit)
      .value
    floored.reads shouldBe 1
    checked(seen.all).map(_.eventType) shouldBe Vector("RUN_STARTED", "RUN_ERROR")
    seen.all.last shouldBe RunError(AguiMapper.FailedMessage, Some(AguiMapper.Codes.Failed))
  }

  /** A store that fails every read of checkpoint `failing` with `StoreUnavailable`, as a store that is down would. */
  final private class FailingRead(underlying: InMemoryCheckpointer, failing: String) extends Checkpointer {
    export underlying.{ checkpoint as _, * }
    @volatile var reads: Int = 0
    def checkpoint(threadId: ThreadId, checkpointId: String): Result[Option[Checkpoint]] =
      if checkpointId == failing then {
        reads += 1
        Left(GraphError.StoreUnavailable("test", "checkpoint", "the store is down"))
      } else underlying.checkpoint(threadId, checkpointId)
  }

  /** A store that fails every read of a thread's history with `StoreUnavailable`, as a store that is down would. */
  final private class FailingHistory(underlying: InMemoryCheckpointer) extends Checkpointer {
    export underlying.{ history as _, * }
    @volatile var reads: Int = 0
    def history(threadId: ThreadId, before: Option[String], limit: Int): Result[Vector[Checkpoint]] = {
      reads += 1
      Left(GraphError.StoreUnavailable("test", "history", "the store is down"))
    }
  }

  /**
   * A store whose first reads of the log report a replay floor of `after + 1`, which no store reports (its floor is
   * above `after + 1` when it refuses): following from that floor would read from `after` again. After that, the store's
   * own answer, so a follower that kept retrying would end, and pass, rather than hang.
   */
  final private class FlooredAtNext(underlying: InMemoryCheckpointer) extends Checkpointer {
    export underlying.{ eventsAfter as _, * }
    @volatile var reads: Int = 0
    def eventsAfter(threadId: ThreadId, afterSeq: Long, limit: Int): Result[Vector[EventRecord]] = {
      reads += 1
      if reads <= 20 then Left(GraphError.ReplayUnavailable(threadId.value, afterSeq + 1))
      else underlying.eventsAfter(threadId, afterSeq, limit)
    }
  }

  "AguiFollow.status" should "end each way an entry closes with one terminal event, as decision 6 maps it" in {
    import AguiFixtures.checkpoint
    val thread  = AguiFixtures.Thread
    val closing = checkpoint(Seq(UserMessage("q"), AssistantMessage("a"))).withOutcome(RunOutcome.Answered)
    val stopped = RunStoppedDetails()
    val noPending: Checkpoint => Result[AgentStatus] = _ => fail("not suspended")
    def ended(terminal: Option[RunEvent], outcome: Option[EntryOutcome], at: Option[Checkpoint] = Some(closing)) = {
      val status = AguiFollow.status(thread, terminal, outcome, at, noPending)
      val events = AguiFixtures.mapper().finished(status.map(AguiFixtures.result(_)), at)
      events.count(e => e.isInstanceOf[RunFinished] || e.isInstanceOf[RunError]) shouldBe 1
      events.last
    }
    def code(e: AguiEvent): Option[String] = e match {
      case RunError(_, c) => c
      case other          => fail(s"expected RUN_ERROR, got $other")
    }
    val done = Some(EntryOutcome.Done(Some("c1"), Some(CheckpointStatus.Completed)))

    code(
      ended(Some(RunEvent.RunTimedOut(stopped)), Some(EntryOutcome.Failed(FailureReason.RunFailed("late"))))
    ) shouldBe
      Some(AguiMapper.Codes.TimedOut)
    ended(Some(RunEvent.RunCancelled(stopped)), done).asInstanceOf[RunFinished].outcome shouldBe AguiOutcome.Cancelled
    ended(None, Some(EntryOutcome.Interrupted(None))).asInstanceOf[RunFinished].outcome shouldBe AguiOutcome.Cancelled
    ended(None, Some(EntryOutcome.Cancelled(CancelReason.ThreadDeleted)), None)
      .asInstanceOf[RunFinished]
      .outcome shouldBe AguiOutcome.Cancelled
    Seq(
      FailureReason.RunFailed("secret details"),
      FailureReason.AttemptsExhausted(3),
      FailureReason.Unrunnable("why"),
      FailureReason.Abandoned
    ).foreach { reason =>
      val last = ended(Some(RunEvent.RunCompleted), Some(EntryOutcome.Failed(reason)))
      code(last) shouldBe Some(AguiMapper.Codes.Failed)
      last.asInstanceOf[RunError].message shouldBe AguiMapper.FailedMessage
    }
    code(ended(None, Some(EntryOutcome.Failed(FailureReason.Blocked("g"))))) shouldBe Some(AguiMapper.Codes.Blocked)
    code(ended(None, Some(EntryOutcome.Failed(FailureReason.OutputInvalid(Vector("e")))))) shouldBe
      Some(AguiMapper.Codes.Failed)
    ended(Some(RunEvent.RunCompleted), done).asInstanceOf[RunFinished].result shouldBe Some(ujson.Str("a"))
    // no closing checkpoint: an error, so no empty snapshot replaces the client's messages
    code(ended(Some(RunEvent.RunCompleted), done, None)) shouldBe Some(AguiMapper.Codes.Failed)

    // a cancel of the entry wins over its last attempt's timeout: the client asked for it
    Seq(EntryOutcome.Cancelled(CancelReason.Requested(None)), EntryOutcome.Interrupted(None)).foreach { outcome =>
      ended(Some(RunEvent.RunTimedOut(stopped)), Some(outcome)).asInstanceOf[RunFinished].outcome shouldBe
        AguiOutcome.Cancelled
    }

    // with exposeErrors the message is the error's own: OutputInvalid's, or the failure's kind, never its details
    val exposing = AguiOptions.default.withExposeErrors(true)
    def exposed(outcome: EntryOutcome): String = {
      val status = AguiFollow.status(thread, None, Some(outcome), Some(closing), noPending)
      AguiFixtures.mapper(exposing).finished(status.map(AguiFixtures.result(_)), Some(closing)).last match {
        case RunError(message, _) => message
        case other                => fail(s"expected RUN_ERROR, got $other")
      }
    }
    exposed(EntryOutcome.Failed(FailureReason.OutputInvalid(Vector("e")))) shouldBe
      GraphError.OutputInvalid(Vector("e")).message
    val failed = exposed(EntryOutcome.Failed(FailureReason.RunFailed("secret details")))
    failed should include("RunFailed")
    (failed should not).include("secret details")
    failed should not be GraphError.OutputInvalid(Vector("e")).message
  }

  "AguiFollow.superseded" should "hold only when the thread's latest checkpoint no longer waits on the entry's interrupts" in {
    import AguiFixtures.checkpoint
    import GraphSnapshot.ParkedContinuation
    def parked(id: String, task: String) =
      ParkedContinuation(id, "tools", VersionedJson(1, ujson.Null), task, "tools", None, None)
    val waiting = Vector(parked("i1", "t1"))
    val base    = checkpoint(Seq(UserMessage("q")))
    val closing = base.withStatus(CheckpointStatus.Suspended).withSnapshot(base.snapshot.withParked(waiting))
    def later(status: CheckpointStatus, on: Vector[ParkedContinuation]) =
      closing.withId("c2").withParent("c1").withStatus(status).withSnapshot(closing.snapshot.withParked(on))

    // the thread still stands at the entry's closing checkpoint: not superseded
    AguiFollow.superseded(closing, closing) shouldBe false
    // a later checkpoint that still waits on the very same interrupts (a state update keeps them): nothing answered
    AguiFollow.superseded(closing, later(CheckpointStatus.Suspended, waiting)) shouldBe false
    // a later turn that answered them: running, completed, or suspended on other interrupts
    AguiFollow.superseded(closing, later(CheckpointStatus.Running, Vector.empty)) shouldBe true
    AguiFollow.superseded(closing, later(CheckpointStatus.Completed, Vector.empty)) shouldBe true
    AguiFollow.superseded(closing, later(CheckpointStatus.Suspended, Vector(parked("i2", "t2")))) shouldBe true
    // the same interrupt id parked again by another task is another turn's interrupt
    AguiFollow.superseded(closing, later(CheckpointStatus.Suspended, Vector(parked("i1", "t9")))) shouldBe true
  }

  "AguiFollow.settled" should "give each recorded outcome's status, as the run's own result had it" in {
    import AguiFixtures.checkpoint
    val answered = checkpoint(Seq(UserMessage("q"), AssistantMessage("a")))
    AguiFollow.settled(answered.withOutcome(RunOutcome.Answered)).value shouldBe AgentStatus.Completed("a")
    AguiFollow.settled(answered.withOutcome(RunOutcome.Truncated)).value shouldBe AgentStatus.Truncated("a")
    AguiFollow.settled(checkpoint(Seq(UserMessage("q"))).withOutcome(RunOutcome.Truncated)).value shouldBe
      AgentStatus.Truncated("")
    AguiFollow.settled(answered.withOutcome(RunOutcome.StepLimitReached)).value shouldBe AgentStatus.StepLimitReached
    AguiFollow.settled(answered.withOutcome(RunOutcome.TokenLimitReached)).value shouldBe AgentStatus.TokenLimitReached
    AguiFollow.settled(answered.withOutcome(RunOutcome.Blocked("g"))).value shouldBe AgentStatus.Blocked("g", None)
    AguiFollow.settled(answered.withOutcome(RunOutcome.OutputInvalid(Vector("e")))).left.value shouldBe
      GraphError.OutputInvalid(Vector("e"))
    AguiFollow.settled(answered.withOutcome(RunOutcome.Failed("kind", "a message"))).left.value.message should not
    include("a message")
    AguiFollow.settled(answered).isLeft shouldBe true
    AguiFollow.settled(checkpoint(Seq(UserMessage("q"))).withOutcome(RunOutcome.Answered)).isLeft shouldBe true
  }
}
