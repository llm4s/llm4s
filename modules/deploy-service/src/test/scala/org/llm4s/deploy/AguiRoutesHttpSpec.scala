package org.llm4s.deploy

import io.undertow.Undertow
import org.llm4s.agent.Agent
import org.llm4s.agent.graph.{
  GraphRuntime,
  InMemoryLiveRelay,
  LiveRelay,
  RelayFrame,
  RelaySettings,
  RelaySubscription,
  ThreadId
}
import org.llm4s.testutil.TestTimeLimit
import org.llm4s.types.Result
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{ Millis, Seconds, Span }

import java.io.{ BufferedReader, InputStreamReader }
import java.net.{ InetSocketAddress, Socket, URI }
import java.net.http.{ HttpClient, HttpRequest, HttpResponse }
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.{ CountDownLatch, TimeUnit }
import scala.collection.mutable
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/**
 * Slice U4 of #2451: the AG-UI routes behind a real server on an ephemeral port, over the in-memory store with the demo
 * agent and a real worker (design `docs/superpowers/specs/2026-12-01-agui-protocol-design.md`, the U4 row): a turn run
 * in-process to `RUN_FINISHED`, an approval round trip over two requests, a reload during a suspension, a dropped
 * connection followed by a new message (`Abandon`), and a queued run followed from another instance. Every response
 * is checked for exactly one terminal event. The expected values come from the design and the demo model's script
 * (a `pause` call, then `Echo: <the user's last message>`).
 */
class AguiRoutesHttpSpec extends AnyFlatSpec with TestTimeLimit with Matchers with Eventually with BeforeAndAfterAll {

  implicit override val patienceConfig: PatienceConfig =
    PatienceConfig(timeout = Span(10, Seconds), interval = Span(20, Millis))

  /** One instance: a fixture's routes, the AG-UI ones included, behind a real server. */
  final private class Instance(fixture: ServiceFixture, agent: Agent, service: AgentService) {
    private val routes = Seq(
      new AgentRoutes(service, fixture.config, None),
      new AguiRoutes(agent, service, fixture.config, org.llm4s.metrics.MetricsCollector.noop)
    )
    private val app      = new DeployApp(DeployServiceConfig("127.0.0.1", 0), () => LlmCheckOutcome.Ready("x"), routes)
    val server: Undertow = Undertow.builder().addHttpListener(0, "127.0.0.1").setHandler(app.defaultHandler).build()
    server.start()
    val port: Int = server.getListenerInfo.get(0).getAddress.asInstanceOf[InetSocketAddress].getPort
  }

  private def instance(fixture: ServiceFixture): Instance = new Instance(fixture, fixture.agent, fixture.service)

  private val plain     = new ServiceFixture(toolDelay = 50.millis)
  private val approving = new ServiceFixture(toolDelay = 50.millis, approval = true)
  private val dropping  = new ServiceFixture(toolDelay = 1.second, aguiKeepAlive = 50.millis)
  private val busy      = new ServiceFixture(toolDelay = 20.millis, aguiKeepAlive = 2.millis)
  private val MaxBody   = 512
  private val capped    = new ServiceFixture(toolDelay = 20.millis, maxBodyBytes = MaxBody)

  /** An in-memory relay that says when it is first subscribed to. */
  final private class Watched extends LiveRelay {
    private val under                    = new InMemoryLiveRelay()
    val subscribed                       = new CountDownLatch(1)
    def settings: RelaySettings          = under.settings
    def publish(frame: RelayFrame): Unit = under.publish(frame)
    def subscribe(threadId: ThreadId)(onFrame: RelayFrame => Unit): Result[RelaySubscription] = {
      val made = under.subscribe(threadId)(onFrame)
      subscribed.countDown()
      made
    }
    def close(): Unit = under.close()
  }

  /** What the instances of `relayed` share beside its store; its worker starts once somebody listens. */
  private val relay    = new Watched
  private val relayed  = new ServiceFixture(toolDelay = 1.second, startWorker = false, relay = relay)
  private val fixtures = Seq(plain, approving, dropping, busy, capped, relayed)

  private val plainAt     = instance(plain)
  private val approvingAt = instance(approving)
  private val droppingAt  = instance(dropping)
  private val busyAt      = instance(busy)
  private val cappedAt    = instance(capped)

  /** A second instance over `plain`'s store: its own runtime and agent, and no worker, as another machine would be. */
  private val otherAt = {
    val agent = ExampleAgent
      .build(plain.config.agentId, new DemoModel(50.millis), new GraphRuntime(plain.store), plain.config)
      .fold(e => throw new IllegalStateException(e.message), identity)
    new Instance(plain, agent, new AgentService(plain.submitter, plain.store, plain.config.agentId, None))
  }

  /** Another instance over `relayed`'s store and relay, with no worker. */
  private val relayedOtherAt = {
    val runtime = new GraphRuntime(relayed.store, relay = relay)
    val agent = ExampleAgent
      .build(relayed.config.agentId, new DemoModel(50.millis), runtime, relayed.config)
      .fold(e => throw new IllegalStateException(e.message), identity)
    new Instance(relayed, agent, new AgentService(relayed.submitter, relayed.store, relayed.config.agentId, None))
  }

  private val repeating = new RepeatsIds(new DemoModel(50.millis))

  /** `plain`'s store, behind a model that gives every call the same id, so ids repeat from one turn to the next. */
  private val repeatingAt = {
    val agent = ExampleAgent
      .build(
        plain.config.agentId,
        repeating,
        new GraphRuntime(plain.store),
        plain.config
      )
      .fold(e => throw new IllegalStateException(e.message), identity)
    new Instance(plain, agent, new AgentService(plain.submitter, plain.store, plain.config.agentId, None))
  }

  private val instances = Seq(plainAt, approvingAt, droppingAt, busyAt, cappedAt, otherAt, repeatingAt, relayedOtherAt)

  private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

  override def afterAll(): Unit = {
    fixtures.foreach(_.stop())
    relay.close()
    instances.foreach(_.server.stop())
  }

  private def request(at: Instance, path: String, headers: Seq[(String, String)]): HttpRequest.Builder = {
    val builder =
      HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:${at.port}$path")).timeout(Duration.ofSeconds(30))
    headers.foreach((k, v) => builder.header(k, v))
    builder
  }

  private def post(at: Instance, path: String, body: String, headers: (String, String)*): HttpResponse[String] =
    client.send(
      request(at, path, headers)
        .POST(HttpRequest.BodyPublishers.ofString(body))
        .header("Content-Type", "application/json")
        .build(),
      HttpResponse.BodyHandlers.ofString()
    )

  private def get(at: Instance, path: String, headers: (String, String)*): HttpResponse[String] =
    client.send(request(at, path, headers).GET().build(), HttpResponse.BodyHandlers.ofString())

  private def thread(): String = s"ag-${java.util.UUID.randomUUID().toString.take(8)}"

  /** A `RunAgentInput` whose last message is the user's `text`. */
  private def input(thread: String, text: String, runId: String = "client-run-1"): ujson.Obj =
    ujson.Obj(
      "threadId" -> thread,
      "runId"    -> runId,
      "messages" -> ujson.Arr(ujson.Obj("id" -> "u1", "role" -> "user", "content" -> text))
    )

  /** The AG-UI events of an SSE body, keep-alive comments dropped, each checked to be one `data:` line. */
  private def events(body: String): Vector[ujson.Obj] =
    body
      .split("\n\n")
      .toVector
      .map(_.linesIterator.filterNot(_.startsWith(":")).toVector)
      .filter(_.nonEmpty)
      .map { lines =>
        withClue(lines)(lines.size shouldBe 1)
        lines.head should startWith("data: ")
        ujson.read(lines.head.stripPrefix("data: ")).obj
      }
      .map(ujson.Obj.from)

  private def types(es: Vector[ujson.Obj]): Vector[String] = es.map(_("type").str)

  /** `es`, after checking it opens with `RUN_STARTED` and ends with its one terminal event. */
  private def closed(es: Vector[ujson.Obj]): Vector[ujson.Obj] = {
    withClue(types(es)) {
      types(es).headOption shouldBe Some("RUN_STARTED")
      types(es).count(t => t == "RUN_FINISHED" || t == "RUN_ERROR") shouldBe 1
      Set("RUN_FINISHED", "RUN_ERROR") should contain(types(es).last)
    }
    es
  }

  private def aguiRun(
    at: Instance,
    thread: String,
    body: ujson.Value,
    headers: (String, String)*
  ): Vector[ujson.Obj] = {
    val response = post(at, s"/agui/threads/$thread", ujson.write(body), headers*)
    withClue(response.body)(response.statusCode shouldBe 200)
    response.headers().firstValue("Content-Type").orElse("") should startWith("text/event-stream")
    closed(events(response.body))
  }

  private def snapshot(es: Vector[ujson.Obj]): Vector[(String, String)] =
    es.filter(_("type").str == "MESSAGES_SNAPSHOT")
      .lastOption
      .getOrElse(fail("no MESSAGES_SNAPSHOT"))("messages")
      .arr
      .toVector
      .map(m => m("role").str -> m.obj.get("content").collect { case ujson.Str(s) => s }.getOrElse(""))

  private def interrupts(es: Vector[ujson.Obj]): Vector[ujson.Obj] = {
    val outcome = es.last("outcome")
    outcome("type").str shouldBe "interrupt"
    outcome("interrupts").arr.toVector.map(v => ujson.Obj.from(v.obj))
  }

  // ---- the U4 row

  "POST /agui/threads/{threadId}" should "run the turn in this process and stream its events, text included, to RUN_FINISHED" in {
    val t       = thread()
    val es      = aguiRun(plainAt, t, input(t, "hello"))
    val started = es.head
    started("threadId").str shouldBe t
    started("runId").str shouldBe "client-run-1"
    es.filter(_("type").str == "TOOL_CALL_START").map(_("toolCallName").str) shouldBe Vector(ExampleAgent.PauseTool)
    es.filter(_("type").str == "TEXT_MESSAGE_CONTENT").map(_("delta").str).mkString shouldBe "Echo: hello"
    types(es).init.last shouldBe "MESSAGES_SNAPSHOT"
    snapshot(es).head shouldBe ("user"      -> "hello")
    snapshot(es).last shouldBe ("assistant" -> "Echo: hello")
    val finished = es.last
    finished("type").str shouldBe "RUN_FINISHED"
    finished("runId").str shouldBe "client-run-1"
    finished("result").str shouldBe "Echo: hello"
    finished("outcome")("type").str shouldBe "success"
  }

  it should "answer an approval over two requests: the interrupt, then the resumed call's result only" in {
    val t     = thread()
    val first = aguiRun(approvingAt, t, input(t, "deploy"))
    val call = first.filter(_("type").str == "TOOL_CALL_START").map(_("toolCallId").str) match {
      case Vector(id) => id
      case other      => fail(s"expected one tool call, got $other")
    }
    val interrupt = interrupts(first) match {
      case Vector(i) => i
      case other     => fail(s"expected one interrupt, got $other")
    }
    interrupt("reason").str shouldBe "tool_call"
    interrupt("toolCallId").str shouldBe call
    interrupt("message").str shouldBe ExampleAgent.ApprovalReason
    types(first).takeRight(3) shouldBe Vector("STATE_SNAPSHOT", "MESSAGES_SNAPSHOT", "RUN_FINISHED")

    val resume = input(t, "deploy", runId = "client-run-2")
    resume("resume") = ujson.Arr(
      ujson.Obj(
        "interruptId" -> interrupt("id").str,
        "status"      -> "resolved",
        "payload"     -> ujson.Obj("approved" -> true)
      )
    )
    val second = aguiRun(approvingAt, t, resume)
    second.filter(_("type").str == "TOOL_CALL_START") shouldBe empty
    second.filter(_("type").str == "TOOL_CALL_RESULT").map(_("toolCallId").str) shouldBe Vector(call)
    second.last("type").str shouldBe "RUN_FINISHED"
    second.last("outcome")("type").str shouldBe "success"
    second.last("result").str shouldBe "Echo: deploy"
  }

  // ---- the front end's own tools (RFC 0017, slice C3)

  /** `body` with a tool the front end runs itself, and the `text` or tool result it brings. */
  private def withPicker(body: ujson.Obj): ujson.Obj = {
    body("tools") = ujson.Arr(
      ujson.Obj(
        "name"        -> "pick_color",
        "description" -> "Lets the user pick a colour",
        "parameters" -> ujson.Obj(
          "type"       -> "object",
          "properties" -> ujson.Obj("current" -> ujson.Obj("type" -> "string")),
          "required"   -> ujson.Arr("current")
        )
      )
    )
    body
  }

  /** The front end's next input: the messages the last run left it with, and what its tool returned for `call`. */
  private def answering(thread: String, run: Vector[ujson.Obj], call: String, result: String): ujson.Obj = {
    val body = input(thread, "")
    val held = run.filter(_("type").str == "MESSAGES_SNAPSHOT").last("messages").arr.toVector
    body("messages") = ujson.Arr.from(
      held :+ ujson.Obj("id" -> "result", "role" -> "tool", "toolCallId" -> call, "content" -> result)
    )
    withPicker(body)
  }

  private def pending(run: Vector[ujson.Obj]): Vector[String] =
    run.last("outcome")("pendingToolCallIds").arr.toVector.map(_.str)

  private def started(run: Vector[ujson.Obj]): Vector[(String, String)] =
    run.filter(_("type").str == "TOOL_CALL_START").map(e => e("toolCallId").str -> e("toolCallName").str)

  it should "have the front end run its own tool: the call ends the run, and the next request's result goes on" in {
    val t     = thread()
    val first = aguiRun(plainAt, t, withPicker(input(t, "paint it")))
    val call = started(first) match {
      case Vector((id, "pick_color")) => id
      case other                      => fail(s"expected one pick_color call, got $other")
    }
    ujson.read(first.find(_("type").str == "TOOL_CALL_ARGS").get("delta").str) shouldBe
      ujson.Obj("current" -> "paint it")
    first.count(_("type").str == "TOOL_CALL_RESULT") shouldBe 0
    pending(first) shouldBe Vector(call)

    val second = aguiRun(plainAt, t, answering(t, first, call, "blue"))
    started(second) shouldBe empty
    second.last("outcome") shouldBe ujson.Obj("type" -> "success")
    second.last("result").str shouldBe "Echo: paint it (pick_color: blue)"
  }

  it should "ask for approval before the front end sees the call, then have it run the tool" in {
    val t     = thread()
    val first = aguiRun(approvingAt, t, withPicker(input(t, "paint it")))
    started(first) shouldBe empty
    val interrupt = interrupts(first) match {
      case Vector(i) => i
      case other     => fail(s"expected one interrupt, got $other")
    }
    interrupt.value.get("toolCallId") shouldBe None
    interrupt("message").str should include("pick_color")
    interrupt("metadata")("llm4s")("tool").str shouldBe "pick_color"
    interrupt("metadata")("llm4s")("arguments") shouldBe ujson.Obj("current" -> "paint it")

    val approve = input(t, "paint it")
    approve("resume") = ujson.Arr(
      ujson.Obj(
        "interruptId" -> interrupt("id").str,
        "status"      -> "resolved",
        "payload"     -> ujson.Obj("approved" -> true)
      )
    )
    val second = aguiRun(approvingAt, t, withPicker(approve))
    val call = started(second) match {
      case Vector((id, "pick_color")) => id
      case other                      => fail(s"expected the approved call, got $other")
    }
    pending(second) shouldBe Vector(call)
    aguiRun(approvingAt, t, answering(t, second, call, "blue")).last("result").str shouldBe
      "Echo: paint it (pick_color: blue)"
  }

  it should "leave the next call waiting when the request that answered the last one is sent again" in {
    // the model calls every tool `call_0`, so only the ids the route gives the calls tell them apart
    val t     = thread()
    val first = aguiRun(repeatingAt, t, withPicker(input(t, "paint it")))
    val old   = answering(t, first, pending(first).head, "blue")
    aguiRun(repeatingAt, t, old).last("result").str shouldBe "Echo: paint it (pick_color: blue)"
    val next = pending(aguiRun(repeatingAt, t, withPicker(input(t, "again"))))
    next should not be pending(first)
    pending(aguiRun(repeatingAt, t, old)) shouldBe next
    // the model's own ids did repeat: one call in each of the two turns, both `call_0`, and none for the request sent
    // again
    repeating.renamed shouldBe 2
  }

  it should "bound the body that brings a front end's tools like any other" in {
    // a short message, under the limit by itself and with its tools: a tool's long description takes it over
    val t    = thread()
    val bare = input(t, "hi")
    ujson.write(bare).length should be < MaxBody
    val body = withPicker(bare)
    // the same body with its usual description is taken
    post(cappedAt, s"/agui/threads/$t", ujson.write(body)).statusCode shouldBe 200
    body("tools")(0)("description") = "d" * MaxBody
    post(cappedAt, s"/agui/threads/$t", ujson.write(body)).statusCode shouldBe 413
  }

  it should "refuse a front end's tool named like the agent's own" in {
    val t    = thread()
    val body = input(t, "hello")
    body("tools") = ujson.Arr(ujson.Obj("name" -> ExampleAgent.PauseTool, "description" -> "mine"))
    val es = aguiRun(plainAt, t, body)
    es.last("code").str shouldBe "llm4s:invalid_client_tool"
    es.last("message").str should include(ExampleAgent.PauseTool)
  }

  it should "send a reload during a suspension its interrupts again, without taking the new message" in {
    val t       = thread()
    val first   = aguiRun(approvingAt, t, input(t, "deploy"))
    val pending = interrupts(first).map(_("id").str)
    pending should have size 1

    val reload = aguiRun(approvingAt, t, input(t, "a new question", runId = "client-run-2"))
    reload.head.obj.get("metadata") shouldBe None // no llm4s run started
    types(reload) shouldBe Vector("RUN_STARTED", "STATE_SNAPSHOT", "MESSAGES_SNAPSHOT", "RUN_FINISHED")
    interrupts(reload).map(_("id").str) shouldBe pending
    snapshot(reload).map(_._2) should not contain "a new question"
    val stored = get(approvingAt, s"/threads/$t")
    ujson.read(stored.body)("status").str shouldBe "suspended"
  }

  it should "run a new message after the client of a cut-off run left (Abandon)" in {
    val t      = thread()
    val socket = new Socket("127.0.0.1", droppingAt.port)
    val body   = ujson.write(input(t, "first")).getBytes(StandardCharsets.UTF_8)
    val head =
      s"POST /agui/threads/$t HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/json\r\n" +
        s"Content-Length: ${body.length}\r\nConnection: close\r\n\r\n"
    socket.getOutputStream.write(head.getBytes(StandardCharsets.UTF_8) ++ body)
    socket.getOutputStream.flush()
    // read until the pause call has started (it takes a second), then leave without a word
    val reader = new BufferedReader(new InputStreamReader(socket.getInputStream, StandardCharsets.UTF_8))
    val read   = mutable.ArrayBuffer.empty[String]
    while !read.lastOption.exists(_.contains("\"TOOL_CALL_START\"")) do
      Option(reader.readLine()).fold(fail(s"the stream ended early: $read"))(read += _)
    socket.close()

    // the server finds the client gone at its next keep-alive, then cancels the run; until the thread is free, a new
    // request is refused as busy, and the client tries again (design, decision 7)
    val second = eventually {
      val es = aguiRun(droppingAt, t, input(t, "second", runId = "client-run-2"))
      es.last.obj.get("code").map(_.str) should not be Some("llm4s:thread_busy")
      es
    }
    second.last("type").str shouldBe "RUN_FINISHED"
    second.last("result").str shouldBe "Echo: second"
    // the first run was cancelled with its call unanswered, and abandoned: the call's result is the abandon's
    val texts = snapshot(second)
    texts.map(_._1) shouldBe Vector("user", "assistant", "tool", "user", "assistant", "tool", "assistant")
    texts(2) shouldBe ("tool"        -> Agent.AbandonedResult)
    texts.last shouldBe ("assistant" -> "Echo: second")
  }

  "GET /agui/runs/{entryId}" should "follow a run queued on another instance: no text events, then the snapshot" in {
    val t      = thread()
    val ticket = post(otherAt, s"/threads/$t/runs", """{"query": "queued hello"}""")
    withClue(ticket.body)(ticket.statusCode shouldBe 202)
    val entry    = ujson.read(ticket.body)("entryId").str
    val response = get(otherAt, s"/agui/runs/$entry")
    response.statusCode shouldBe 200
    val es = closed(events(response.body))

    es.head("threadId").str shouldBe t
    es.head("runId").str shouldBe entry
    types(es).filter(x => x.startsWith("TEXT_") || x.startsWith("TOOL_CALL") || x.startsWith("REASONING")) shouldBe
      empty
    types(es).init.last shouldBe "MESSAGES_SNAPSHOT"
    snapshot(es).last shouldBe ("assistant" -> "Echo: queued hello")
    es.last("type").str shouldBe "RUN_FINISHED"
    es.last("result").str shouldBe "Echo: queued hello"
    // the worker of `plain`'s instance ran it: the other instance has none
    plain.submitter
      .entry(None, org.llm4s.agent.service.EntryId.parse(entry).toOption.get)
      .toOption
      .get
      .attempts
      .map(_.holder) should contain only plain.worker.holder
  }

  it should "bring the text and tool calls of a run on another instance while it runs, with a relay" in {
    val t      = thread()
    val ticket = post(relayedOtherAt, s"/threads/$t/runs", """{"query": "relayed hello"}""")
    withClue(ticket.body)(ticket.statusCode shouldBe 202)
    val entry = ujson.read(ticket.body)("entryId").str
    val response = client.send(
      request(relayedOtherAt, s"/agui/runs/$entry", Nil).GET().build(),
      HttpResponse.BodyHandlers.ofLines()
    )
    response.statusCode shouldBe 200
    relay.subscribed.await(10, TimeUnit.SECONDS) shouldBe true
    relayed.worker.start()

    val lines = response.body.iterator.asScala.map { line =>
      // the call takes a second: what is read by now was sent while the run was going
      if line.contains("\"TOOL_CALL_START\"") then
        ujson.read(get(relayedOtherAt, s"/runs/$entry").body)("state").str shouldBe "open"
      line
    }.toVector
    val es = closed(events(lines.mkString("\n")))
    es.filter(_("type").str == "TOOL_CALL_START").map(_("toolCallName").str) shouldBe Vector(ExampleAgent.PauseTool)
    es.filter(_("type").str == "TEXT_MESSAGE_CONTENT").map(_("delta").str).mkString shouldBe "Echo: relayed hello"
    types(es).init.last shouldBe "MESSAGES_SNAPSHOT"
    snapshot(es).last shouldBe ("assistant" -> "Echo: relayed hello")
    es.last("result").str shouldBe "Echo: relayed hello"
  }

  // ---- the sweep: tenants, malformed input

  "The AG-UI routes" should "keep one tenant's thread and run from another tenant" in {
    val t     = thread()
    val owner = aguiRun(plainAt, t, input(t, "private words"), "X-Tenant-Id" -> "tenant-a")
    owner.last("result").str shouldBe "Echo: private words"
    val before = get(plainAt, s"/threads/$t", "X-Tenant-Id" -> "tenant-a").body

    val other = aguiRun(plainAt, t, input(t, "show me", runId = "client-run-2"), "X-Tenant-Id" -> "tenant-b")
    other.last("type").str shouldBe "RUN_ERROR"
    other.foreach(e => (ujson.write(e) should not).include("private words"))
    val none = aguiRun(plainAt, t, input(t, "and me", runId = "client-run-3"))
    none.last("type").str shouldBe "RUN_ERROR"
    // neither attempt touched tenant-a's thread: its checkpoint, status and messages are as they were
    get(plainAt, s"/threads/$t", "X-Tenant-Id" -> "tenant-a").body shouldBe before
    ujson.read(before)("status").str shouldBe "completed"

    val ticket = post(plainAt, s"/threads/${thread()}/runs", """{"query": "x"}""", "X-Tenant-Id" -> "tenant-a")
    val entry  = ujson.read(ticket.body)("entryId").str
    // RunQueue.entry: an id issued but not held for the caller's tenant, another tenant's included, is TicketExpired
    Seq(get(plainAt, s"/agui/runs/$entry", "X-Tenant-Id" -> "tenant-b"), get(plainAt, s"/agui/runs/$entry")).foreach {
      response =>
        response.statusCode shouldBe 410
        (response.body should not).include("RUN_STARTED")
        (response.body should not).include("threadId")
    }
  }

  it should "still open and close the stream when the entry is gone between the route's check and the follow" in {
    import org.llm4s.agent.service.{ QueueError, RunQueue, RunQueueSettings, RunSubmitter }
    val reads = new java.util.concurrent.atomic.AtomicInteger(0)
    val real  = plain.store.runQueue
    // a queue whose entry reads fail after the first, as when retention reclaims the entry just after the route's check
    val reclaiming = java.lang.reflect.Proxy
      .newProxyInstance(
        classOf[RunQueue].getClassLoader,
        Array(classOf[RunQueue]),
        (_, method, args) =>
          if method.getName == "entry" && reads.incrementAndGet() > 1 then
            Left(QueueError.TicketExpired(args(1).asInstanceOf[org.llm4s.agent.service.EntryId]))
          else method.invoke(real, (if args == null then Array.empty[AnyRef] else args)*)
      )
      .asInstanceOf[RunQueue]
    val service = new AgentService(
      new RunSubmitter(reclaiming, plain.store, RunQueueSettings()),
      plain.store,
      plain.config.agentId,
      None
    )
    val at       = new Instance(plain, plain.agent, service)
    val ticket   = post(plainAt, s"/threads/${thread()}/runs", """{"query": "x"}""")
    val entry    = ujson.read(ticket.body)("entryId").str
    val response = get(at, s"/agui/runs/$entry")
    at.server.stop()
    response.statusCode shouldBe 200
    val es = closed(events(response.body))
    types(es) shouldBe Vector("RUN_STARTED", "RUN_ERROR")
    es.head("runId").str shouldBe entry
    es.last("code").str shouldBe "llm4s:failed"
  }

  it should "send every response whole while its keep-alive writes often" in {
    // a keep-alive every 2 ms: the request ends while one is being written, many times over
    (1 to 25).foreach { i =>
      val t  = thread()
      val es = aguiRun(busyAt, t, input(t, s"turn $i"))
      es.last("type").str shouldBe "RUN_FINISHED"
      es.last("result").str shouldBe s"Echo: turn $i"
    }
  }

  it should "count an entry it could no longer read, and a client gone while it says so" in {
    import org.llm4s.agent.agui.{ AguiEvent, AguiMetrics }
    final class Counting extends org.llm4s.metrics.MetricsCollector {
      val counts = new java.util.concurrent.ConcurrentHashMap[(String, Seq[String]), Double]()
      def observeRequest(p: String, m: String, o: org.llm4s.metrics.Outcome, d: FiniteDuration): Unit = ()
      def addTokens(p: String, m: String, i: Long, o: Long): Unit                                     = ()
      def recordCost(p: String, m: String, c: Double): Unit                                           = ()
      override def increment(metric: org.llm4s.metrics.Metric.Counter, labels: Seq[String], amount: Double): Unit =
        counts.merge((metric.name, labels), amount, _ + _): Unit
    }
    val ticket = post(plainAt, s"/threads/${thread()}/runs", """{"query": "x"}""")
    val id     = org.llm4s.agent.service.EntryId.parse(ujson.read(ticket.body)("entryId").str).toOption.get
    val entry  = plain.submitter.entry(None, id).toOption.get

    val written = new Counting
    val seen    = mutable.ArrayBuffer.empty[AguiEvent]
    AguiRoutes.unreadable("assistant", written, entry, e => seen += e)
    seen.map(_.eventType) shouldBe Seq("RUN_STARTED", "RUN_ERROR")
    written.counts.get((AguiMetrics.Runs.name, Seq("assistant", "error"))) shouldBe 1.0
    written.counts.get((AguiMetrics.Errors.name, Seq("assistant", "llm4s:failed"))) shouldBe 1.0

    val gone = new Counting
    // the client's IOException stays in the route, and the request counts as client_gone, not as an error
    AguiRoutes.unreadable("assistant", gone, entry, _ => throw new java.io.IOException("gone"))
    scala.jdk.CollectionConverters.MapHasAsScala(gone.counts).asScala.toMap shouldBe
      Map((AguiMetrics.Runs.name, Seq("assistant", "client_gone")) -> 1.0)
  }

  "An AG-UI response body" should "never interrupt its keep-alive, even mid-write when the request ends" in {
    val interrupted = new java.util.concurrent.atomic.AtomicInteger(0)
    (1 to 5).foreach { _ =>
      val writing = new java.util.concurrent.CountDownLatch(1)
      // a slow client: the keep-alive's write takes 100 ms, and the request ends during it
      val out = new java.io.OutputStream {
        override def write(b: Int): Unit = ()
        override def write(b: Array[Byte], off: Int, len: Int): Unit =
          if Thread.currentThread().getName == "sse-keep-alive" then {
            writing.countDown()
            if org.llm4s.error.CancelledError.catchInterrupt(Thread.sleep(100)).isLeft then
              interrupted.incrementAndGet(): Unit
          }
      }
      new SseStream(5.millis, _ => writing.await(5, java.util.concurrent.TimeUnit.SECONDS): Unit)
        .writeBytesTo(out)
      writing.getCount shouldBe 0
    }
    interrupted.get shouldBe 0
  }

  it should "end its keep-alive quietly, and leave the request's thread uninterrupted" in {
    // the keep-alive is a virtual thread, so what escapes it goes to the default handler
    val escaped  = new java.util.concurrent.atomic.AtomicInteger(0)
    val previous = Thread.getDefaultUncaughtExceptionHandler
    Thread.setDefaultUncaughtExceptionHandler { (thread, error) =>
      if thread.getName == "sse-keep-alive" then escaped.incrementAndGet(): Unit
      else if previous != null then previous.uncaughtException(thread, error)
    }
    val out = new java.io.ByteArrayOutputStream()
    scala.util.Using.resource(new AutoCloseable {
      def close(): Unit = Thread.setDefaultUncaughtExceptionHandler(previous)
    }) { _ =>
      (1 to 3).foreach { _ =>
        // the body outlasts a few keep-alives, so the request ends while the keep-alive sleeps; the stream joins the
        // keep-alive before it returns, and a thread runs its uncaught handler before it ends
        new SseStream(20.millis, _ => Thread.sleep(110)).writeBytesTo(out)
        Thread.currentThread().isInterrupted shouldBe false
      }
      escaped.get shouldBe 0
      new String(out.toByteArray, StandardCharsets.UTF_8) should include(AgentRoutes.KeepAlive)
    }
  }

  "The AG-UI routes" should "answer a body that is no RunAgentInput, or names another thread, with 400 and no stack trace" in {
    val t = thread()
    Seq(
      "not json",
      "[]",
      """{"threadId": "x"}""",
      ujson.write(input("another-thread", "hi"))
    ).foreach { body =>
      withClue(body) {
        val response = post(plainAt, s"/agui/threads/$t", body)
        response.statusCode shouldBe 400
        response.headers().firstValue("Content-Type").orElse("") should startWith("application/json")
        ujson.read(response.body)("error").str shouldBe "ValidationError"
        // no stack trace: the message may name a parser's exception class, never its frames
        (response.body should not).include("\tat ")
        (response.body should not).include("at org.")
      }
    }
    get(plainAt, "/agui/runs/not-an-entry").statusCode shouldBe 400
    // entry ids are positive numbers: one far above any issued is unknown
    get(plainAt, s"/agui/runs/${Long.MaxValue}").statusCode shouldBe 404
  }

  it should "refuse what the run refuses as RUN_ERROR in the stream: an invalid runId" in {
    val t  = thread()
    val es = aguiRun(plainAt, t, input(t, "hi", runId = "not valid!"))
    types(es) shouldBe Vector("RUN_STARTED", "RUN_ERROR")
    es.last("code").str shouldBe "llm4s:invalid_run_id"
  }

  // #4172: the body was read whole, whatever its size
  it should "run a body of exactly maxBodyBytes, and answer a longer one 413 without parsing it" in {
    val t     = thread()
    val text  = "a" * (MaxBody - ujson.write(input(t, "")).length)
    val atCap = input(t, text)
    ujson.write(atCap).getBytes(StandardCharsets.UTF_8).length shouldBe MaxBody
    snapshot(aguiRun(cappedAt, t, atCap)).last shouldBe ("assistant" -> s"Echo: $text")

    Seq(
      ujson.write(input(t, text + "a")),
      // parsed, this one would be a 400
      "x" * (MaxBody + 1),
      "x" * (4 * 1024 * 1024)
    ).foreach { body =>
      withClue(s"${body.length} bytes") {
        val response = post(cappedAt, s"/agui/threads/$t", body)
        response.statusCode shouldBe 413
        response.headers().firstValue("Content-Type").orElse("") should startWith("application/json")
        ujson.read(response.body) shouldBe
          ujson.Obj("error" -> "PayloadTooLarge", "message" -> s"the body must be at most $MaxBody bytes")
      }
    }
    // the server still answers after the bodies it refused
    types(aguiRun(cappedAt, t, input(t, "again"))).last shouldBe "RUN_FINISHED"
  }
}

/**
 * A model whose every tool call has the id `call_0`, so ids repeat across turns, as a provider's may. The agent it is
 * given to is built without streaming, so only `complete` is called.
 */
final private class RepeatsIds(inner: org.llm4s.llmconnect.LLMClient) extends org.llm4s.llmconnect.LLMClient {
  import org.llm4s.llmconnect.model.*
  private val count = new java.util.concurrent.atomic.AtomicInteger()

  /** The tool calls given `call_0` so far. */
  def renamed: Int = count.get
  private def same(c: Completion): Completion =
    count.addAndGet(c.message.toolCalls.size): Unit
    c.withMessage(
      c.message.withToolCalls(c.message.toolCalls.map(t => ToolCall(ToolCallId("call_0"), t.name, t.arguments)))
    )
  override def complete(conversation: Conversation, options: CompletionOptions) =
    inner.complete(conversation, options).map(same)
  override def streamComplete(conversation: Conversation, options: CompletionOptions)(onChunk: StreamedChunk => Unit) =
    complete(conversation, options)
  override def contextWindow: Int     = inner.contextWindow
  override def reserveCompletion: Int = inner.reserveCompletion
}
