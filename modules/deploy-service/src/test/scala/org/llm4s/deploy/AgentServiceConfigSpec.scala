package org.llm4s.deploy

import org.llm4s.agent.graph.postgres.RelayProtection
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import pureconfig.ConfigSource

import scala.concurrent.duration.*

/** [[AgentServiceConfig]] from `llm4s.deploy-service` (design 4.60). */
class AgentServiceConfigSpec extends AnyFlatSpec with Matchers {

  private val SecretText = "whsec_MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw"

  /** 32 bytes in Base64. */
  private val RelayKey = java.util.Base64.getEncoder.encodeToString(Array.tabulate[Byte](32)(_.toByte))

  private val defaults =
    """agent { id = "assistant", model = "demo", toolDelay = 2 seconds }
      |events { wait = 15 seconds, pageSize = 100 }
      |metrics { enabled = true }""".stripMargin

  private def source(overrides: String = ""): ConfigSource =
    ConfigSource.string(s"llm4s.deploy-service { $defaults\n$overrides }")

  "AgentServiceConfig" should "read reference.conf's defaults" in {
    AgentServiceConfig.load(ConfigSource.default) shouldBe Right(AgentServiceConfig.default)
    AgentServiceConfig.load(source()) shouldBe Right(AgentServiceConfig.default)
  }

  it should "read every setting" in {
    val loaded = AgentServiceConfig.load(
      source(
        """agent { id = "helper", model = "PROVIDER", toolDelay = 0 seconds }
          |events { wait = 1 second, pageSize = 7 }
          |metrics.enabled = false""".stripMargin
      )
    )
    loaded.map(c => (c.agentId.value, c.model, c.toolDelay, c.eventsWait, c.pageSize, c.metricsEnabled)) shouldBe
      Right(("helper", AgentModel.Provider, Duration.Zero, 1.second, 7, false))
  }

  it should "refuse an unknown model, a negative delay, a zero wait, a page size out of range and a bad agent id" in {
    Seq(
      """agent.model = "gpt""""           -> "agent.model",
      "agent.toolDelay = -1 second"       -> "agent.toolDelay",
      "events.wait = 0 seconds"           -> "events.wait",
      "events.pageSize = 0"               -> "events.pageSize",
      "events.pageSize = 1001"            -> "events.pageSize",
      """agent.id = """""                 -> "agent.id",
      """metrics.enabled = "sometimes"""" -> "metrics.enabled",
      """events.wait = "soon""""          -> "events.wait"
    ).foreach { (setting, key) =>
      withClue(setting) {
        AgentServiceConfig.load(source(setting)).left.map(_.message) match {
          case Left(message) => message should include(s"llm4s.deploy-service.$key")
          case Right(config) => fail(s"accepted $config")
        }
      }
    }
  }

  it should "report the original value of an unknown model" in {
    AgentServiceConfig
      .load(source("""agent.model = "GPT-4o""""))
      .left
      .map(_.message)
      .left
      .getOrElse(fail("accepted an unknown model")) should include("'GPT-4o'")
  }

  it should "report the value of a zero events wait" in {
    AgentServiceConfig
      .load(source("events.wait = 0 seconds"))
      .left
      .map(_.message)
      .left
      .getOrElse(fail("accepted a zero events wait")) should include("was 0")
  }

  it should "report the value of a zero AG-UI keep-alive" in {
    AgentServiceConfig
      .load(source("agui.keepAlive = 0 seconds"))
      .left
      .map(_.message)
      .left
      .getOrElse(fail("accepted a zero keep-alive")) should include("was 0")
  }

  // ---- the AG-UI settings (#2451, slice U4) ----

  it should "read the approval switch and the AG-UI keep-alive, both optional" in {
    AgentServiceConfig.load(source()).map(c => (c.approval, c.aguiKeepAlive)) shouldBe Right((false, 15.seconds))
    AgentServiceConfig
      .load(source("agent.approval = true\nagui.keepAlive = 2 seconds"))
      .map(c => (c.approval, c.aguiKeepAlive)) shouldBe Right((true, 2.seconds))
  }

  it should "refuse a keep-alive or an events wait above half the server's write timeout, and a zero keep-alive" in {
    // Undertow ends a connection at the first write after a silence longer than its write timeout; a keep-alive follows
    // a wait plus a store read and a write, so the wait keeps half the timeout as headroom
    AgentServiceConfig.WriteTimeout shouldBe 30.seconds
    AgentServiceConfig.MaxSilence shouldBe 15.seconds
    Seq(
      "agui.keepAlive = 16 seconds"  -> "agui.keepAlive",
      "agui.keepAlive = 29 seconds"  -> "agui.keepAlive",
      "agui.keepAlive = 30 seconds"  -> "agui.keepAlive",
      "agui.keepAlive = 0 seconds"   -> "agui.keepAlive",
      "a2a.keepAlive = 16 seconds"   -> "a2a.keepAlive",
      "a2a.keepAlive = 0 seconds"    -> "a2a.keepAlive",
      "a2a.keepAlive = -1 seconds"   -> "a2a.keepAlive",
      """a2a.keepAlive = "often""""  -> "a2a.keepAlive",
      "events.wait = 16 seconds"     -> "events.wait",
      "events.wait = 29 seconds"     -> "events.wait",
      "events.wait = 45 seconds"     -> "events.wait",
      """agent.approval = "maybe"""" -> "agent.approval"
    ).foreach { (setting, key) =>
      withClue(setting) {
        AgentServiceConfig.load(source(setting)).left.map(_.message) match {
          case Left(message) => message should include(s"llm4s.deploy-service.$key")
          case Right(config) => fail(s"accepted $config")
        }
      }
    }
    AgentServiceConfig.load(source("agui.keepAlive = 15 seconds\nevents.wait = 15 seconds")).isRight shouldBe true
  }

  // ---- the A2A settings (#2450, slice A4) ----

  it should "read the A2A endpoint's URL, and refuse one a client could not call" in {
    AgentServiceConfig.load(source()).map(_.a2aUrl) shouldBe Right("http://localhost:8080/a2a")
    AgentServiceConfig.load(source("""a2a.url = "https://agents.example.com/a2a"""")).map(_.a2aUrl) shouldBe
      Right("https://agents.example.com/a2a")
    Seq("/a2a", "agents.example.com/a2a", "ftp://agents.example.com/a2a", "").foreach { url =>
      withClue(url) {
        AgentServiceConfig.load(source(s"""a2a.url = "$url"""")).left.map(_.message) match {
          case Left(message) => message should include("llm4s.deploy-service.a2a.url")
          case Right(config) => fail(s"accepted $config")
        }
      }
    }
  }

  it should "keep an A2A stream less silent than the official Python client allows, apart from AG-UI's" in {
    // a2a-sdk leaves httpx's default, which gives up on a read after 5 seconds without data
    val PythonClientReadTimeout = 5.seconds
    def keepAlives(settings: String) =
      AgentServiceConfig.load(source(settings)).map(c => (c.a2aKeepAlive, c.aguiKeepAlive))
    keepAlives("") shouldBe Right((3.seconds, 15.seconds))
    AgentServiceConfig.default.a2aKeepAlive should be < PythonClientReadTimeout
    // what the packaged reference.conf says, which a deployment runs with
    AgentServiceConfig.load(ConfigSource.default).map(_.a2aKeepAlive) shouldBe Right(3.seconds)
    keepAlives("agui.keepAlive = 10 seconds") shouldBe Right((3.seconds, 10.seconds))
    keepAlives("a2a.keepAlive = 15 seconds") shouldBe Right((15.seconds, 15.seconds))
  }

  it should "refuse the same silences in a configuration built in code" in {
    an[IllegalArgumentException] should be thrownBy AgentServiceConfig.default.copy(eventsWait = 16.seconds)
    an[IllegalArgumentException] should be thrownBy AgentServiceConfig.default.copy(aguiKeepAlive = 29.seconds)
    an[IllegalArgumentException] should be thrownBy AgentServiceConfig.default.copy(a2aKeepAlive = 16.seconds)
    AgentServiceConfig.default.copy(eventsWait = 15.seconds, aguiKeepAlive = 15.seconds).eventsWait shouldBe 15.seconds
  }

  // ---- the live relay (#3458, slice R4) ----

  it should "relay nothing unless told to, and take plaintext, or sealed with a key of 32 bytes" in {
    AgentServiceConfig.load(source()).map(_.relay) shouldBe Right(None)
    AgentServiceConfig.load(source("""relay.mode = "off"""")).map(_.relay) shouldBe Right(None)
    AgentServiceConfig.load(source("""relay.mode = "PlainText"""")).map(_.relay) shouldBe
      Right(Some(RelayProtection.Plaintext))
    val sealing = AgentServiceConfig.load(source(s"""relay { mode = "sealed", key = "$RelayKey" }"""))
    sealing.map(_.relay) should matchPattern { case Right(Some(RelayProtection.Sealed(_, _))) => }
    (sealing.toString should not).include(RelayKey)
  }

  it should "refuse a relay of an unknown mode, and a sealed one with no key or a bad one, never echoing it" in {
    Seq(
      """relay.mode = "on""""                                -> "relay.mode",
      "relay.mode = { sealed = true }"                       -> "relay.mode",
      """relay.mode = "sealed""""                            -> "relay.key",
      """relay { mode = "sealed", key = " " }"""             -> "relay.key",
      """relay { mode = "sealed", key = "c2hvcnQ=" }"""      -> "relay.key",
      """relay { mode = "sealed", key = "not base64 !!" }""" -> "relay.key"
    ).foreach { (setting, key) =>
      withClue(setting) {
        AgentServiceConfig.load(source(setting)).left.map(_.message) match {
          case Left(message) =>
            message should include(s"llm4s.deploy-service.$key")
            (message should not).include("c2hvcnQ")
            (message should not).include("not base64")
          case Right(config) => fail(s"accepted $config")
        }
      }
    }
  }

  // ---- the one webhook endpoint (#2447, slice H4) ----

  it should "read maxBodyBytes as a size or a number of bytes, 10 MiB by default" in {
    AgentServiceConfig.default.maxBodyBytes shouldBe 10 * 1024 * 1024
    AgentServiceConfig.load(source()).map(_.maxBodyBytes) shouldBe Right(10 * 1024 * 1024)
    AgentServiceConfig.load(source("maxBodyBytes = 64 KiB")).map(_.maxBodyBytes) shouldBe Right(65536)
    AgentServiceConfig.load(source("maxBodyBytes = 1")).map(_.maxBodyBytes) shouldBe Right(1)
    AgentServiceConfig.load(source(s"maxBodyBytes = ${Int.MaxValue}")).map(_.maxBodyBytes) shouldBe
      Right(Int.MaxValue)
  }

  it should "refuse a maxBodyBytes below 1, above what one array holds or not a size, naming the key and the value" in {
    Seq("0" -> "was 0", "-1" -> "-1", "2 GiB" -> "was 2147483648", """"plenty"""" -> "plenty").foreach {
      (value, shown) =>
        withClue(value) {
          val message =
            AgentServiceConfig
              .load(source(s"maxBodyBytes = $value"))
              .left
              .map(_.message)
              .left
              .getOrElse(fail("accepted"))
          message should include("llm4s.deploy-service.maxBodyBytes")
          message should include(shown)
        }
    }
    an[IllegalArgumentException] should be thrownBy AgentServiceConfig.default.copy(maxBodyBytes = 0)
  }

  it should "configure no webhook endpoint when no url is set" in {
    AgentServiceConfig.load(source()).map(_.webhook) shouldBe Right(None)
    AgentServiceConfig.load(source(s"""webhook { name = "default", secret = "$SecretText" }""")).map(_.webhook) shouldBe
      Right(None)
  }

  it should "configure one endpoint, under its name, from a url and a secret" in {
    val loaded = AgentServiceConfig.load(
      source(
        s"""webhook { name = "orders", url = "https://hooks.example.com/llm4s", secret = "$SecretText" }"""
      )
    )
    val (name, endpoint) = loaded.toOption.flatMap(_.webhook).getOrElse(fail(s"no endpoint: $loaded"))
    name.value shouldBe "orders"
    endpoint.url.toString shouldBe "https://hooks.example.com/llm4s"
    endpoint.secrets.map(_.reveal) shouldBe Vector(SecretText)
    endpoint.allowPrivateAddresses shouldBe false
  }

  it should "take an http url only for an endpoint that allows private addresses" in {
    val http = s"""webhook { url = "http://127.0.0.1:9000/hook", secret = "$SecretText" }"""
    AgentServiceConfig.load(source(http)).left.map(_.message).left.getOrElse(fail("accepted http")) should
      include("llm4s.deploy-service.webhook")
    val allowed = AgentServiceConfig.load(source(http + "\nwebhook.allowPrivateAddresses = true"))
    allowed.toOption.flatMap(_.webhook).map(_._2.allowPrivateAddresses) shouldBe Some(true)
  }

  it should "refuse a url with no secret, a bad secret and a bad name, never echoing the secret" in {
    val url = """webhook.url = "https://hooks.example.com/T0SECRETPATH""""
    Seq(
      url                                                                     -> "webhook.secret",
      s"""$url\nwebhook.secret = "whsec_c2hvcnQ=""""                          -> "webhook.secret",
      s"""$url\nwebhook.secret = "$SecretText"\nwebhook.name = "no spaces"""" -> "webhook.name"
    ).foreach { (setting, key) =>
      withClue(setting) {
        AgentServiceConfig.load(source(setting)).left.map(_.message) match {
          case Left(message) =>
            message should include(s"llm4s.deploy-service.$key")
            (message should not).include("c2hvcnQ")
            (message should not).include(SecretText)
            (message should not).include("T0SECRETPATH")
          case Right(config) => fail(s"accepted $config")
        }
      }
    }
  }

  // ---- the one schedule (#2446, slice C5) ----

  it should "configure no schedule when no cron is set" in {
    AgentServiceConfig.load(source("""schedule { id = "example", zone = "UTC" }""")).map(_.schedule) shouldBe Right(
      None
    )
  }

  it should "configure one schedule from a cron, with reference.conf's id, zone, query and keepFor by default" in {
    val loaded = AgentServiceConfig.load(source("""schedule.cron = "0 9 * * MON-FRI"""")).toOption.flatMap(_.schedule)
    val s      = loaded.getOrElse(fail("no schedule"))
    s.id.value shouldBe "example"
    s.cron.toString shouldBe "0 9 * * MON-FRI"
    s.zone shouldBe java.time.ZoneId.of("UTC")
    s.query shouldBe "Scheduled check-in"
    s.keepFor shouldBe 7.days
    val full = AgentServiceConfig
      .load(
        source(
          """schedule { id = "daily-report", cron = "30 2 * * *", zone = "Europe/London", query = "Report",
            |  keepFor = 2 hours }""".stripMargin
        )
      )
      .toOption
      .flatMap(_.schedule)
      .getOrElse(fail("no schedule"))
    (full.id.value, full.zone.getId, full.query, full.keepFor) shouldBe
      (("daily-report", "Europe/London", "Report", 2.hours))
  }

  it should "refuse a bad cron, zone, id, empty query or a keepFor that is not positive, naming the key" in {
    Seq(
      """schedule.cron = "61 * * * *""""                                -> "schedule.cron",
      "schedule.cron = \"* * * * *\"\nschedule.zone = \"Mars/Olympus\"" -> "schedule.zone",
      "schedule.cron = \"* * * * *\"\nschedule.id = \"no spaces\""      -> "schedule.id",
      "schedule.cron = \"* * * * *\"\nschedule.query = \" \""           -> "schedule.query",
      "schedule.cron = \"* * * * *\"\nschedule.keepFor = 0 seconds"     -> "schedule.keepFor"
    ).foreach { (overrides, key) =>
      withClue(overrides) {
        AgentServiceConfig.load(source(overrides)).left.toOption.map(_.message).getOrElse(fail("accepted")) should
          include(s"llm4s.deploy-service.$key")
      }
    }
  }

  it should "refuse a configuration with no llm4s.deploy-service block" in {
    AgentServiceConfig.load(ConfigSource.string("other = 1")).isLeft shouldBe true
  }
}
