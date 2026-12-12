package org.llm4s.deploy

import com.sun.net.httpserver.{ HttpExchange, HttpServer }
import org.llm4s.agent.graph.postgres.{ PgCheckpointerDb, PostgresCheckpointer, PostgresCheckpointerConfig }
import org.llm4s.agent.service.{ DeliveryState, EntryId, WebhookDelivery }
import org.llm4s.it.tags.Docker
import org.llm4s.security.Secret
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.{ Signaler, ThreadSignaler, TimeLimitedTests }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{ Minutes, Span }

import java.lang.ProcessBuilder.Redirect
import java.net.{ InetSocketAddress, ServerSocket, URI }
import java.net.http.{ HttpClient, HttpRequest, HttpResponse }
import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, Path, Paths }
import java.time.Duration
import java.util.Base64
import java.util.concurrent.{ ConcurrentLinkedQueue, CountDownLatch, Executors, TimeUnit }
import java.util.concurrent.atomic.{ AtomicBoolean, AtomicReference }
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.{ Try, Using }

/**
 * The acceptance test of run-completion webhooks (#2447, design, slice H4): three processes of the example agent
 * service, each a plain JVM running `DeployServiceMain` with its own worker and webhook dispatcher, share one Postgres
 * schema, and every one sends to one endpoint - a receiver in this JVM that verifies each delivery's Standard Webhooks
 * signature with its own HMAC.
 *
 * The receiver holds the first delivery it is sent open, mid-request. The test reads that delivery's lease holder from
 * the outbox table, finds the instance whose dispatcher it is (each instance logs its dispatcher's holder as it starts),
 * and kills it with `kill -9` while the request is still open. Once the lease expires (the attempt timeout plus 20 s)
 * another instance's dispatcher takes the delivery and sends it again.
 *
 * What the design's H4 row asks: the receiver sees every closed entry at least once, and no id that is not an entry's
 * delivery. Every signature verifies, and the held delivery is seen at least twice (at least once, not exactly once).
 *
 * Tier 2 (`@Docker`): the database is [[PgCheckpointerDb]]'s.
 */
@Docker
class WebhookDeliveryExitSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll with TimeLimitedTests {

  override def timeLimit: Span               = Span(4, Minutes)
  override val defaultTestSignaler: Signaler = ThreadSignaler

  private val SecretText = "whsec_MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw"
  private val Ttl        = 4.seconds
  private val ToolDelay  = 1.second

  private val schema = PgCheckpointerDb.freshSchema()
  private val http   = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

  private def freePort(): Int = Using.resource(new ServerSocket(0))(_.getLocalPort)

  // ---- the receiver ----

  final case class Received(id: String, timestamp: String, signature: String, body: String) {
    def payload: ujson.Value = ujson.read(body)
    def verified: Boolean = signature.split(' ').contains(WebhookDeliveryExitSpec.sign(SecretText, id, timestamp, body))
  }

  /** Records every POST; holds the first open until [[release]], answers the rest `204`. */
  final class Receiver {
    val received          = new ConcurrentLinkedQueue[Received]()
    val held              = new AtomicReference[Option[Received]](None)
    val heldArrived       = new CountDownLatch(1)
    @volatile var heldAt  = 0L
    private val holding   = new AtomicBoolean(true)
    private val released  = new CountDownLatch(1)
    private val server    = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 50)
    private val executors = Executors.newCachedThreadPool()

    server.setExecutor(executors)
    server.createContext("/hook", (exchange: HttpExchange) => handle(exchange))
    server.start()

    val url: String = s"http://127.0.0.1:${server.getAddress.getPort}/hook"

    private def handle(exchange: HttpExchange): Unit = {
      val body         = new String(exchange.getRequestBody.readAllBytes(), StandardCharsets.UTF_8)
      def h(n: String) = Option(exchange.getRequestHeaders.getFirst(n)).getOrElse("")
      val got          = Received(h("webhook-id"), h("webhook-timestamp"), h("webhook-signature"), body)
      received.add(got)
      if (holding.compareAndSet(true, false)) {
        held.set(Some(got))
        heldAt = System.nanoTime()
        heldArrived.countDown()
        released.await(2, TimeUnit.MINUTES): Unit
      }
      // the held request's sender is dead by now: its answer goes nowhere
      Try(exchange.sendResponseHeaders(204, -1))
      Try(exchange.close()): Unit
    }

    def release(): Unit = released.countDown()
    def stop(): Unit = {
      release()
      server.stop(0)
      executors.shutdownNow(): Unit
    }
  }

  private val receiver = new Receiver

  // ---- the instances ----

  /** One example-service process, labelled `label`, logging its dispatcher's lease holder. */
  final class Instance(val label: String) {
    @volatile var port: Int                     = 0
    val log: Path                               = Files.createTempFile(s"llm4s-$label-", ".log")
    @volatile private var proc: Option[Process] = None

    def start(): Unit = {
      port = freePort()
      val java = Path.of(System.getProperty("java.home"), "bin", "java").toString
      val settings = Vector(
        s"logback.configurationFile=$logbackFile",
        s"llm4s.agent.checkpointer.postgres.schema=$schema",
        "llm4s.agent.checkpointer.postgres.callTimeout=1s",
        "llm4s.agent.checkpointer.postgres.connectionTimeout=1s",
        "llm4s.agent.checkpointer.postgres.maxPoolSize=6",
        s"llm4s.agent.runtime.claims.ttl=${Ttl.toMillis}ms",
        "llm4s.agent.runtime.claims.renewEvery=1s",
        s"llm4s.agent.queue.lease.ttl=${Ttl.toMillis}ms",
        "llm4s.agent.queue.lease.renewEvery=1s",
        "llm4s.agent.worker.pollInterval=200ms",
        "llm4s.agent.worker.drain.grace=5s",
        "llm4s.agent.worker.drain.exitTimeout=2s",
        // a held request outlives the attempt timeout only if the process dies first; the lease is this plus 20 s
        "llm4s.agent.webhooks.attemptTimeout=5s",
        "llm4s.agent.webhooks.pollInterval=200ms",
        "llm4s.agent.webhooks.backoff.initial=1s",
        "llm4s.agent.webhooks.backoff.max=5s"
      ).map(s => s"-D$s")
      val classpath = sys.props
        .get("llm4s.test.classpathFile") // sbt 2's forked tests run in a worker: the build writes the classpath (#3191)
        .map(f => Files.readString(Paths.get(f)).trim)
        .getOrElse(System.getProperty("java.class.path"))
      val command =
        Vector(java, "-Xmx256m") ++ settings ++ Vector("-cp", classpath, "org.llm4s.deploy.DeployServiceMain")
      val builder =
        new ProcessBuilder(command.asJava).redirectErrorStream(true).redirectOutput(Redirect.appendTo(log.toFile))
      val env = builder.environment()
      env.put("PORT", port.toString)
      env.put("LLM4S_CHECKPOINTER", "postgres")
      env.put("LLM4S_CHECKPOINTER_POSTGRES_URL", PgCheckpointerDb.jdbcUrl)
      env.put("LLM4S_CHECKPOINTER_POSTGRES_USER", PgCheckpointerDb.user)
      env.put("LLM4S_CHECKPOINTER_POSTGRES_PASSWORD", PgCheckpointerDb.password)
      env.put("LLM4S_RUNTIME_LABEL", label)
      env.put("LLM4S_WORKER_LABEL", label)
      env.put("LLM4S_SERVICE_TOOL_DELAY", s"${ToolDelay.toMillis} milliseconds")
      env.put("LLM4S_SERVICE_WEBHOOK_URL", receiver.url)
      env.put("LLM4S_SERVICE_WEBHOOK_SECRET", SecretText)
      env.put("LLM4S_SERVICE_WEBHOOK_ALLOW_PRIVATE", "true")
      proc = Some(builder.start())
    }

    def process: Process = proc.getOrElse(fail(s"$label was never started"))
    def output: String   = Try(Files.readString(log)).getOrElse("")

    /** The lease holder of this instance's webhook dispatcher, from its start-up log line. */
    def dispatcherHolder: Option[String] =
      """Webhook dispatcher (webhooks-[0-9a-f]+) started""".r.findFirstMatchIn(output).map(_.group(1))

    def awaitReady(): Unit = {
      val deadline = System.nanoTime() + 90.seconds.toNanos
      while (!get("/ready").exists(_.statusCode() == 200) && System.nanoTime() < deadline) {
        if (!process.isAlive) fail(s"$label exited before it was ready:\n$output")
        TimeUnit.MILLISECONDS.sleep(100)
      }
      withClue(output)(get("/ready").map(_.statusCode()) shouldBe Some(200))
    }

    def kill(): Unit = {
      process.destroyForcibly()
      process.waitFor(30, TimeUnit.SECONDS) shouldBe true
    }

    def stop(): Unit = proc.filter(_.isAlive).foreach { p =>
      p.destroy()
      if (!p.waitFor(30, TimeUnit.SECONDS)) p.destroyForcibly(): Unit
    }

    def request(path: String): HttpRequest.Builder =
      HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:$port$path")).timeout(Duration.ofSeconds(30))

    def get(path: String): Option[HttpResponse[String]] =
      Try(http.send(request(path).GET().build(), HttpResponse.BodyHandlers.ofString())).toOption

    def post(path: String, body: String): HttpResponse[String] =
      http.send(
        request(path).POST(HttpRequest.BodyPublishers.ofString(body)).build(),
        HttpResponse.BodyHandlers.ofString()
      )

    override def toString: String = label
  }

  /** WARN for everything, as `modules/it`'s own logback, but INFO for the dispatcher, whose start names its holder. */
  private lazy val logbackFile: Path = {
    val file = Files.createTempFile("llm4s-webhook-it-logback-", ".xml")
    Files.writeString(
      file,
      """<configuration>
        |  <appender name="STDOUT" class="ch.qos.logback.core.ConsoleAppender">
        |    <encoder><pattern>%d{HH:mm:ss.SSS} [%thread] %-5level %logger{36} - %msg%n</pattern></encoder>
        |  </appender>
        |  <logger name="org.llm4s.agent.service.WebhookDispatcher" level="INFO"/>
        |  <root level="WARN"><appender-ref ref="STDOUT"/></root>
        |</configuration>""".stripMargin
    )
    file
  }

  private val instances = Vector(new Instance("hook-a"), new Instance("hook-b"), new Instance("hook-c"))

  @volatile private var opened: Option[PostgresCheckpointer] = None
  private def store: PostgresCheckpointer                    = opened.getOrElse(fail("the store is not open"))

  override def beforeAll(): Unit = if (PgCheckpointerDb.enabled) {
    instances.foreach(_.start())
    instances.foreach(_.awaitReady())
    opened = Some(
      PostgresCheckpointer
        .open(
          PgCheckpointerDb.jdbcUrl,
          PgCheckpointerDb.user,
          Secret(PgCheckpointerDb.password),
          PostgresCheckpointerConfig(schema)
        )
        .fold(e => throw new IllegalStateException(e.message), identity)
    )
  }

  override def afterAll(): Unit = {
    if (PgCheckpointerDb.enabled) {
      instances.foreach(_.stop())
      opened.foreach(_.close())
      PgCheckpointerDb.dropSchema(schema)
    }
    receiver.stop()
  }

  // ---- helpers ----

  private def await[A](what: String, within: FiniteDuration = 90.seconds)(probe: => Option[A]): A = {
    val deadline = System.nanoTime() + within.toNanos
    var found    = probe
    while (found.isEmpty && System.nanoTime() < deadline) {
      TimeUnit.MILLISECONDS.sleep(50)
      found = probe
    }
    found.getOrElse(fail(s"timed out after $within waiting for $what\n$logs"))
  }

  private def logs: String =
    instances
      .map(i => s"---- ${i.label} ----\n${i.output.linesIterator.toVector.takeRight(30).mkString("\n")}")
      .mkString("\n")

  private def post(via: Instance, path: String, body: ujson.Value): ujson.Value = {
    val reply = via.post(path, ujson.write(body))
    withClue(reply.body())(reply.statusCode() should (be(202).or(be(200))))
    ujson.read(reply.body())
  }

  private def submit(via: Instance, thread: String, policy: String = "reject"): EntryId = {
    val ticket = post(
      via,
      s"/threads/$thread/runs",
      ujson.Obj("query" -> s"finish $thread", "policy" -> policy, "webhook" -> "default")
    )
    EntryId.parse(ticket("entryId").str).fold(e => fail(e.message), identity)
  }

  private def delivery(id: EntryId): Option[WebhookDelivery] =
    store.webhookOutbox.delivery(None, id).fold(e => fail(e.message), identity)

  private def leaseHolderOf(deliveryId: String): Option[String] =
    PgCheckpointerDb.withConnection { c =>
      Using.resource(
        c.prepareStatement(
          s"""SELECT lease_holder FROM "$schema".checkpoint_webhook_deliveries WHERE delivery_id = ?"""
        )
      ) { st =>
        st.setLong(1, deliveryId.toLong)
        Using.resource(st.executeQuery())(rs => if (rs.next()) Option(rs.getString(1)) else None)
      }
    }

  // ---- the acceptance test ----

  "Three example-service instances on one Postgres with one webhook endpoint" should
    "deliver every closed entry at least once, signed, with no stray id, though the instance sending one is killed mid-request" in {
      PgCheckpointerDb.require()

      // runs through every instance, and one entry cancelled before it runs: a close no worker makes
      val runs      = instances.zipWithIndex.flatMap((via, i) => (1 to 3).map(n => submit(via, s"hook-$i-$n")))
      val busy      = submit(instances.head, "hook-busy")
      val cancelled = submit(instances(1), "hook-busy", policy = "enqueue")
      post(instances(2), s"/runs/${cancelled.value}/cancel", ujson.Obj())
      val entries = runs :+ busy :+ cancelled

      // the first delivery any instance sends is held open; kill the instance whose dispatcher holds its lease
      receiver.heldArrived.await(90, TimeUnit.SECONDS) shouldBe true
      val held   = receiver.held.get.getOrElse(fail("no held delivery"))
      val holder = await(s"the lease holder of delivery ${held.id}")(leaseHolderOf(held.id))
      val sender =
        await(s"the instance whose dispatcher is $holder")(instances.find(_.dispatcherHolder.contains(holder)))
      sender.kill()
      // killed inside the attempt timeout (5 s): the request was still open, not settled as a timeout first
      (System.nanoTime() - receiver.heldAt).nanos should be < 5.seconds
      receiver.release()

      // every entry closes (a run on the killed instance's worker is recovered elsewhere) and is delivered
      entries.foreach(id =>
        await(s"entry ${id.value} to close")(store.runQueue.entry(None, id).toOption.filterNot(_.isOpen))
      )
      val delivered = entries.map { id =>
        id -> await(s"the delivery of entry ${id.value}", 2.minutes)(
          delivery(id).filter(_.state == DeliveryState.Delivered)
        )
      }.toMap

      val got = receiver.received.asScala.toVector
      withClue(got.filterNot(_.verified).map(_.id))(got.forall(_.verified) shouldBe true)

      // no id that is not an entry's delivery, and each body is that delivery's
      val byDeliveryId = delivered.map((entryId, d) => d.id.value.toString -> entryId)
      got.foreach { r =>
        withClue(r.body) {
          byDeliveryId.keySet should contain(r.id)
          r.payload("id").str shouldBe r.id
          r.payload("type").str shouldBe "llm4s.run.closed"
          r.payload("data")("entryId").num.toLong shouldBe byDeliveryId(r.id).value
        }
      }

      // every closed entry at least once
      val seen = got.map(_.payload("data")("entryId").num.toLong).toSet
      entries.map(_.value).toSet.diff(seen) shouldBe empty

      // the held delivery: sent again after its sender died, so seen at least twice, and attempted at least twice
      got.count(_.id == held.id) should be >= 2
      delivered(byDeliveryId(held.id)).attempts should be >= 2
      instances.filterNot(_ == sender).foreach(i => withClue(i.output)(i.process.isAlive shouldBe true))
    }
}

object WebhookDeliveryExitSpec {

  /** Standard Webhooks' `v1` signature of `body` sent as `id` at `timestamp`, computed independently of llm4s. */
  def sign(secret: String, id: String, timestamp: String, body: String): String = {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(new SecretKeySpec(Base64.getDecoder.decode(secret.stripPrefix("whsec_")), "HmacSHA256"))
    "v1," + Base64.getEncoder.encodeToString(mac.doFinal(s"$id.$timestamp.$body".getBytes(StandardCharsets.UTF_8)))
  }
}
