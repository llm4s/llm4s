package org.llm4s.deploy

import org.llm4s.agent.agui.{ AguiEvent, AguiRun, AguiScope }
import org.llm4s.agent.graph.InMemoryCheckpointer
import org.llm4s.agent.graph.postgres.RelayProtection
import org.llm4s.agent.graph.spi.CheckpointStore
import org.llm4s.agent.service.EntryId
import org.llm4s.error.ConfigurationError
import org.llm4s.testutil.TestTimeLimit
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{ Millis, Seconds, Span }

import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/**
 * [[ServiceRuntime]] opened from configuration alone - here `reference.conf`'s defaults: the `memory` store, the demo
 * agent and Prometheus metrics (design 4.60).
 */
class ServiceRuntimeSpec extends AnyFlatSpec with TestTimeLimit with Matchers with Eventually {

  private val SecretText = "whsec_MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw"

  implicit override val patienceConfig: PatienceConfig =
    PatienceConfig(timeout = Span(15, Seconds), interval = Span(50, Millis))

  "ServiceRuntime.open" should "open the configured store, run queued runs, record metrics, then drain and close" in {
    val runtime = ServiceRuntime.open(AgentServiceConfig.default.copy(toolDelay = 10.millis)).toOption.get
    runtime.store.kind shouldBe "memory"
    runtime.start()
    eventually(runtime.service.ready().status shouldBe 200)

    val entry = runtime.service.submit(None, "metered", """{"query": "count me"}""", None).body("entryId").str
    eventually(runtime.service.entry(None, entry).body("state").str shouldBe "done")

    val text = runtime.metricsText.map(_()).getOrElse(fail("metrics are on by default"))
    text should include("llm4s_agent_runs_started_total")

    runtime.drain()
    runtime.service.ready().status shouldBe 503
    runtime.drain().finished shouldBe empty
    runtime.close()
    runtime.store.isClosed shouldBe true
    runtime.close()
  }

  "ServiceRuntime.over" should "serve no metrics with metrics off, and close a store it was given" in {
    val memory  = new InMemoryCheckpointer()
    val store   = CheckpointStore.unmanaged("memory", memory).withRunQueue(memory.runQueue)
    val bare    = CheckpointStore.unmanaged("bare", new InMemoryCheckpointer())
    val runtime = ServiceRuntime.over(store, AgentServiceConfig.default.copy(metricsEnabled = false)).toOption.get
    runtime.metricsText shouldBe None
    runtime.close()
    store.isClosed shouldBe true

    ServiceRuntime.over(bare, AgentServiceConfig.default).isLeft shouldBe true
  }

  // ---- the webhook dispatcher (#2447, slice H4) ----

  /** A local receiver recording each POST's headers and body, answering 204. */
  final private class Receiver {
    final case class Received(id: String, timestamp: String, signature: String, body: String)
    val received = new java.util.concurrent.ConcurrentLinkedQueue[Received]()
    private val server =
      com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext(
      "/hook",
      exchange => {
        val body = new String(exchange.getRequestBody.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
        def h(name: String) = Option(exchange.getRequestHeaders.getFirst(name)).getOrElse("")
        received.add(Received(h("webhook-id"), h("webhook-timestamp"), h("webhook-signature"), body))
        exchange.sendResponseHeaders(204, -1)
        exchange.close()
      }
    )
    server.start()
    val url: String  = s"http://127.0.0.1:${server.getAddress.getPort}/hook"
    def stop(): Unit = server.stop(0)
  }

  /** Standard Webhooks' `v1` signature, computed here independently of the library. */
  private def expectedSignature(id: String, timestamp: String, body: String): String = {
    val key = java.util.Base64.getDecoder.decode(SecretText.stripPrefix("whsec_"))
    val mac = javax.crypto.Mac.getInstance("HmacSHA256")
    mac.init(new javax.crypto.spec.SecretKeySpec(key, "HmacSHA256"))
    "v1," + java.util.Base64.getEncoder.encodeToString(
      mac.doFinal(s"$id.$timestamp.$body".getBytes(java.nio.charset.StandardCharsets.UTF_8))
    )
  }

  "ServiceRuntime with a webhook" should "deliver a signed delivery when a run naming it closes, and stop on close" in {
    val receiver = new Receiver
    val endpoint = org.llm4s.agent.service.WebhookEndpoint
      .of(receiver.url, org.llm4s.security.Secret(SecretText), allowPrivateAddresses = true)
      .toOption
      .get
    val name     = org.llm4s.agent.service.WebhookName.of("default").toOption.get
    val memory   = new InMemoryCheckpointer()
    val config   = AgentServiceConfig.default.copy(toolDelay = 10.millis, webhook = Some(name -> endpoint))
    val noOutbox = CheckpointStore.unmanaged("memory", memory).withRunQueue(memory.runQueue)
    ServiceRuntime.over(noOutbox, config).isLeft shouldBe true // a configured webhook needs the store's outbox
    val store   = noOutbox.withWebhookOutbox(memory.webhookOutbox)
    val runtime = ServiceRuntime.over(store, config).toOption.get
    runtime.start()

    val reply = runtime.service.submit(None, "hooked", """{"query": "tell me", "webhook": "default"}""", None)
    withClue(reply)(reply.status shouldBe 202)
    val entryId = reply.body("entryId").str
    eventually(receiver.received.size shouldBe 1)

    val got     = receiver.received.peek()
    val payload = ujson.read(got.body)
    payload("type").str shouldBe "llm4s.run.closed"
    payload("id").str shouldBe got.id
    payload("data")("entryId").num.toLong.toString shouldBe entryId
    payload("data")("outcome")("state").str shouldBe "done"
    got.signature shouldBe expectedSignature(got.id, got.timestamp, got.body)

    runtime.service.submit(None, "plain", """{"query": "no hook", "webhook": "other"}""", None).status shouldBe 400
    runtime.close()
    receiver.stop()
  }

  // ---- the live relay (#3458, slice R4) ----

  /** The text a client following a queued run is sent, with the service's relay as `relay` says. */
  private def followed(relay: Option[RelayProtection]): String = {
    val memory  = new InMemoryCheckpointer()
    val store   = CheckpointStore.unmanaged("memory", memory).withRunQueue(memory.runQueue)
    val config  = AgentServiceConfig.default.copy(toolDelay = 500.millis, relay = relay)
    val runtime = ServiceRuntime.over(store, config).fold(e => fail(e.message), identity)
    val entry   = runtime.service.submit(None, "followed", """{"query": "hello"}""", None).body("entryId").str
    val sent    = new ConcurrentLinkedQueue[AguiEvent]()
    // from before the worker starts: the text comes after the tool's delay, long after this has subscribed
    val follower = Thread.ofVirtual().start { () =>
      AguiRun.follow(
        runtime.agent,
        runtime.service.submitter,
        EntryId.parse(entry).fold(e => fail(e.message), identity),
        AguiScope.Unscoped
      )(e => sent.add(e): Unit): Unit
    }
    eventually(sent.asScala.collect { case e: AguiEvent.RunStarted => e } should have size 1)
    runtime.start()
    follower.join(java.time.Duration.ofSeconds(20)) shouldBe true
    runtime.close()
    sent.asScala.toVector.last shouldBe a[AguiEvent.RunFinished]
    sent.asScala.collect { case AguiEvent.TextMessageContent(_, delta) => delta }.mkString
  }

  "ServiceRuntime with a relay" should "bring a queued run's text to who follows it, and none without" in {
    followed(Some(RelayProtection.Plaintext)) shouldBe "Echo: hello"
    followed(None) shouldBe ""
  }

  it should "refuse a relay for a store whose instances cannot reach each other through it" in {
    val memory = new InMemoryCheckpointer()
    val store  = CheckpointStore.unmanaged("sqlite", memory).withRunQueue(memory.runQueue)
    ServiceRuntime.over(store, AgentServiceConfig.default.copy(relay = Some(RelayProtection.Plaintext))) match {
      case Left(e: ConfigurationError) =>
        e.message should include("llm4s.deploy-service.relay.mode")
        e.message should include("sqlite")
      case other => fail(s"expected a ConfigurationError, got $other")
    }
  }

  // ---- the scheduler (#2446, slice C5) ----

  private def example(cron: String = "0 9 * * MON-FRI") =
    ExampleSchedule(
      org.llm4s.agent.service.ScheduleId.of("example").toOption.get,
      org.llm4s.agent.service.CronExpression.parse(cron).toOption.get,
      java.time.ZoneId.of("Europe/London"),
      "Scheduled check-in",
      2.hours
    )

  "ServiceRuntime with a schedule" should "create it at start, naming the webhook, and take an existing one as done" in {
    val receiver = new Receiver
    val endpoint = org.llm4s.agent.service.WebhookEndpoint
      .of(receiver.url, org.llm4s.security.Secret(SecretText), allowPrivateAddresses = true)
      .toOption
      .get
    val name   = org.llm4s.agent.service.WebhookName.of("default").toOption.get
    val memory = new InMemoryCheckpointer()
    val store = CheckpointStore
      .unmanaged("memory", memory)
      .withRunQueue(memory.runQueue)
      .withWebhookOutbox(memory.webhookOutbox)
      .withScheduleStore(memory.scheduleStore)
    val config = AgentServiceConfig.default.copy(webhook = Some(name -> endpoint), schedule = Some(example()))
    val first  = ServiceRuntime.over(store, config).toOption.get
    first.scheduler shouldBe defined
    val stored = memory.scheduleStore.schedule(None, example().id).toOption.get
    stored.webhook shouldBe Some(name)
    stored.cron shouldBe example().cron
    stored.zone shouldBe example().zone
    stored.target shouldBe org.llm4s.agent.service.ScheduleTarget.FreshThread(Some(2.hours))
    stored.agentId shouldBe config.agentId
    stored.input shouldBe org.llm4s.agent.service.QueuedInput.query("Scheduled check-in")

    // a second instance, or a restart, over the same store: the schedule exists, which is not an error
    val second = ServiceRuntime.over(store, config.copy(schedule = Some(example("0 10 * * *")))).toOption.get
    memory.scheduleStore.schedule(None, example().id).toOption.get.revision shouldBe stored.revision
    second.start()
    second.close()
    first.close()
    receiver.stop()
  }

  it should "refuse a schedule its store cannot keep, and name no webhook when none is configured" in {
    val memory   = new InMemoryCheckpointer()
    val noKeeper = CheckpointStore.unmanaged("memory", memory).withRunQueue(memory.runQueue)
    ServiceRuntime.over(noKeeper, AgentServiceConfig.default.copy(schedule = Some(example()))).isLeft shouldBe true
    val store = noKeeper.withScheduleStore(memory.scheduleStore)
    // no webhook configured: a schedule never names one the service could not deliver
    val fine = ServiceRuntime.over(store, AgentServiceConfig.default.copy(schedule = Some(example()))).toOption.get
    memory.scheduleStore.schedule(None, example().id).toOption.get.webhook shouldBe None
    fine.close()
  }

  it should "refuse a run naming a webhook when none is configured" in {
    val memory  = new InMemoryCheckpointer()
    val store   = CheckpointStore.unmanaged("memory", memory).withRunQueue(memory.runQueue)
    val runtime = ServiceRuntime.over(store, AgentServiceConfig.default).toOption.get
    runtime.service.submit(None, "t", """{"query": "q", "webhook": "default"}""", None).status shouldBe 400
    runtime.close()
  }
}
