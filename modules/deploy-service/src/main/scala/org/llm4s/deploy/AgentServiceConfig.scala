package org.llm4s.deploy

import org.llm4s.agent.encryption.{ EncryptionKey, KeyId, StaticKeySource }
import org.llm4s.agent.graph.postgres.RelayProtection
import org.llm4s.agent.AgentId
import org.llm4s.agent.service.{ CronExpression, ScheduleId, WebhookEndpoint, WebhookName }
import org.llm4s.error.ConfigurationError
import org.llm4s.security.Secret
import org.llm4s.types.Result
import com.typesafe.config.Config
import pureconfig.ConfigSource

import java.time.ZoneId
import java.util.Locale
import scala.concurrent.duration.*
import scala.util.Try

/** Which model the example agent calls: the built-in demo model, or the application's default provider. */
enum AgentModel:
  case Demo, Provider

/**
 * The one schedule the example service keeps (#2446): `query` run by the service's agent on a fresh thread at each time
 * `cron` names in `zone`, the thread deleted `keepFor` after its firing. Created when the service starts, unless the
 * store already has a schedule `id`; its firings name the service's webhook, when one is configured.
 */
final case class ExampleSchedule(
  id: ScheduleId,
  cron: CronExpression,
  zone: ZoneId,
  query: String,
  keepFor: FiniteDuration
)

/**
 * How the example agent service runs (design 4.60), read from `llm4s.deploy-service`; the defaults are in this
 * module's `reference.conf`:
 *
 * {{{
 * llm4s.deploy-service {
 *   agent   { id = "assistant", model = "demo", toolDelay = 2 seconds }  # LLM4S_SERVICE_MODEL, LLM4S_SERVICE_TOOL_DELAY
 *   agent.approval = false                                                 # LLM4S_SERVICE_APPROVAL
 *   agui    { keepAlive = 15 seconds }
 *   a2a     { url = "http://localhost:8080/a2a", keepAlive = 3 seconds }   # LLM4S_SERVICE_A2A_URL
 *   maxBodyBytes = 10 MiB                                                  # LLM4S_SERVICE_MAX_BODY_BYTES
 *   events  { wait = 15 seconds, pageSize = 100 }
 *   relay   { mode = "off", key = ... }                                    # LLM4S_SERVICE_RELAY, LLM4S_SERVICE_RELAY_KEY
 *   metrics { enabled = true }                                             # LLM4S_SERVICE_METRICS
 *   webhook { name = "default", url = ..., secret = ..., allowPrivateAddresses = false }
 *   schedule { id = "example", cron = ..., zone = "UTC", query = "...", keepFor = 7 days }
 * }
 * }}}
 *
 * `webhook` is the one endpoint a run may name (`"webhook": "<name>"`, #2447): set when `url` is
 * (`LLM4S_SERVICE_WEBHOOK_URL`, with `LLM4S_SERVICE_WEBHOOK_SECRET` and `LLM4S_SERVICE_WEBHOOK_ALLOW_PRIVATE`), and
 * then sent to by the service's webhook dispatcher.
 *
 * `schedule` is the one schedule the service creates at start (#2446): set when `cron` is
 * (`LLM4S_SERVICE_SCHEDULE_CRON`, with `LLM4S_SERVICE_SCHEDULE_ZONE`).
 *
 * The store, the queue, the worker and the claims are `llm4s-agent`'s own blocks, `llm4s.agent.*`.
 *
 * @param agentId        the id queue entries name
 * @param model          the demo model, or the default provider
 * @param toolDelay      how long the demo model's tool call takes; zero answers at once, with no tool call
 * @param eventsWait     how long one read of a followed run waits for a commit before a keep-alive is sent
 * @param pageSize       the most events one read of a followed run returns
 * @param metricsEnabled whether `GET /metrics` serves the runtime's metrics
 * @param webhook        the one webhook endpoint runs may name, under its name; `None` when no `url` is set
 * @param schedule       the schedule the service creates at start; `None` when no `cron` is set
 * @param approval       whether each tool call waits for a person's approval, so a run suspends on it: the demo model's
 *                       `pause`, and a front end's own tools
 * @param aguiKeepAlive  how often an AG-UI response sends a keep-alive comment, which also finds a client that left
 * @param maxBodyBytes   the longest body a POST route reads; a longer one is answered `413` and is not parsed
 * @param relay          how the runs' live events are relayed between the instances that share the store, so that
 *                       `GET /agui/runs/{entryId}` brings a queued run's text as it is written; `None` for no relay
 * @param a2aUrl         the URL of `POST /a2a` as A2A clients reach it, which the agent card names
 * @param a2aKeepAlive   how often a streamed A2A response sends a keep-alive comment, which also finds a client that
 *                       left
 */
final case class AgentServiceConfig(
  agentId: AgentId,
  model: AgentModel,
  toolDelay: FiniteDuration,
  eventsWait: FiniteDuration,
  pageSize: Int,
  metricsEnabled: Boolean,
  webhook: Option[(WebhookName, WebhookEndpoint)] = None,
  schedule: Option[ExampleSchedule] = None,
  approval: Boolean = false,
  aguiKeepAlive: FiniteDuration = 15.seconds,
  maxBodyBytes: Int = AgentServiceConfig.DefaultMaxBodyBytes,
  a2aUrl: String = AgentServiceConfig.DefaultA2aUrl,
  relay: Option[RelayProtection] = None,
  a2aKeepAlive: FiniteDuration = AgentServiceConfig.DefaultA2aKeepAlive
):
  // built in code too, not only by `load`: no event stream may stay silent long enough for the write timeout.
  // A thrown `require`, not a `Result`, deliberately: this is an unpublished example, `load` already returns these
  // as a `ConfigurationError`, and a value built in code past that check is a programming error the service must
  // not start with, since its first quiet stream would be cut off
  require(
    AgentServiceConfig.withinWriteTimeout(eventsWait),
    s"eventsWait must be at most ${AgentServiceConfig.MaxSilence}, was $eventsWait"
  )
  require(
    AgentServiceConfig.withinWriteTimeout(aguiKeepAlive),
    s"aguiKeepAlive must be at most ${AgentServiceConfig.MaxSilence}, was $aguiKeepAlive"
  )
  require(
    AgentServiceConfig.withinWriteTimeout(a2aKeepAlive),
    s"a2aKeepAlive must be at most ${AgentServiceConfig.MaxSilence}, was $a2aKeepAlive"
  )
  require(maxBodyBytes >= 1, s"maxBodyBytes must be at least 1, was $maxBodyBytes")

object AgentServiceConfig:

  /** The path of the service's block. */
  val Path: String = "llm4s.deploy-service"

  /**
   * How long one write to a client may take (`DeployServiceMain`'s server option). Undertow ends the connection at the
   * first write after a silence longer than this, not only on a write that blocks, so every event stream writes more
   * often. Defined before [[default]], which checks against it.
   */
  val WriteTimeout: FiniteDuration = 30.seconds

  /**
   * The longest `events.wait`, `agui.keepAlive` and `a2a.keepAlive`: half the write timeout. A keep-alive follows a
   * wait plus a store read and its own write (`GET /runs/{entryId}/events`), so a wait just under the timeout could
   * still exceed it.
   */
  val MaxSilence: FiniteDuration = WriteTimeout / 2

  private[deploy] def withinWriteTimeout(gap: FiniteDuration): Boolean = gap <= MaxSilence

  /**
   * `maxBodyBytes` when the configuration does not set it: 10 MiB, the limit `MCPServer` has for a request. Defined
   * before [[default]], which is built with it.
   */
  val DefaultMaxBodyBytes: Int = 10 * 1024 * 1024

  /** `a2a.url` when the configuration does not set it. Defined before [[default]], which is built with it. */
  val DefaultA2aUrl: String = "http://localhost:8080/a2a"

  /**
   * `a2a.keepAlive` when the configuration does not set it: below the 5 seconds without data after which the official
   * Python client (`a2a-sdk`, with `httpx`'s default timeout) gives up on a stream. Defined before [[default]], which is
   * built with it.
   */
  val DefaultA2aKeepAlive: FiniteDuration = 3.seconds

  /** The defaults of `reference.conf`, for tests that build a service in code. */
  val default: AgentServiceConfig =
    AgentServiceConfig(AgentId.of("assistant").toOption.get, AgentModel.Demo, 2.seconds, 15.seconds, 100, true)

  /**
   * Load from `source`, which must contain an `llm4s.deploy-service` block. `DeployServiceMain`, the application's
   * edge, passes the process's configuration.
   */
  def load(source: ConfigSource): Result[AgentServiceConfig] =
    source.at(Path).load[Config].left.map(f => invalid(Path, f.prettyPrint())).flatMap { c =>
      def field[A](name: String)(read: => A): Result[A] =
        Try(read).toEither.left.map(e => invalid(s"$Path.$name", e.getMessage))
      def duration(name: String): Result[FiniteDuration] =
        field(name)(c.getDuration(name).toNanos.nanos).flatMap { d =>
          Either.cond(d >= Duration.Zero, d, invalid(s"$Path.$name", s"must not be negative, was $d"))
        }
      def keepAlive(name: String, default: FiniteDuration): Result[FiniteDuration] =
        if !c.hasPath(name) then Right(default)
        else
          for
            every <- duration(name)
            _     <- Either.cond(every > Duration.Zero, (), invalid(s"$Path.$name", s"must be positive, was $every"))
            _     <- belowWriteTimeout(name, every)
          yield every
      for
        rawId    <- field("agent.id")(c.getString("agent.id"))
        agentId  <- AgentId.of(rawId).left.map(e => invalid(s"$Path.agent.id", e.message))
        rawModel <- field("agent.model")(c.getString("agent.model"))
        model    <- modelOf(rawModel)
        delay    <- duration("agent.toolDelay")
        wait     <- duration("events.wait")
        _        <- Either.cond(wait > Duration.Zero, (), invalid(s"$Path.events.wait", s"must be positive, was $wait"))
        _        <- belowWriteTimeout("events.wait", wait)
        pageSize <- field("events.pageSize")(c.getInt("events.pageSize"))
        _ <- Either.cond(
          pageSize >= 1 && pageSize <= 1000,
          (),
          invalid(s"$Path.events.pageSize", s"must be 1 to 1000, was $pageSize")
        )
        metrics  <- field("metrics.enabled")(c.getBoolean("metrics.enabled"))
        webhook  <- webhookOf(c)
        schedule <- scheduleOf(c)
        approval <-
          if c.hasPath("agent.approval") then field("agent.approval")(c.getBoolean("agent.approval")) else Right(false)
        aguiKeepAlive <- keepAlive("agui.keepAlive", 15.seconds)
        a2aKeepAlive  <- keepAlive("a2a.keepAlive", DefaultA2aKeepAlive)
        maxBody <-
          if !c.hasPath("maxBodyBytes") then Right(DefaultMaxBodyBytes.toLong)
          else field("maxBodyBytes")(c.getBytes("maxBodyBytes").longValue)
        _ <- Either.cond(
          maxBody >= 1 && maxBody <= Int.MaxValue,
          (),
          invalid(s"$Path.maxBodyBytes", s"must be 1 to ${Int.MaxValue} bytes, was $maxBody")
        )
        relay  <- relayOf(c)
        a2aUrl <- if c.hasPath("a2a.url") then field("a2a.url")(c.getString("a2a.url")) else Right(DefaultA2aUrl)
        _      <- A2aRoutes.card(a2aUrl).validated.left.map(e => invalid(s"$Path.a2a.url", e.message))
      yield AgentServiceConfig(
        agentId,
        model,
        delay,
        wait,
        pageSize,
        metrics,
        webhook,
        schedule,
        approval,
        aguiKeepAlive,
        maxBody.toInt,
        a2aUrl,
        relay,
        a2aKeepAlive
      )
    }

  /**
   * The `webhook` block's endpoint, when it sets a `url`. The URL and the secret are never echoed in an error: the
   * library's own messages for them name the rule, not the value.
   */
  private def webhookOf(c: Config): Result[Option[(WebhookName, WebhookEndpoint)]] =
    if !c.hasPath("webhook.url") then Right(None)
    else
      def at(key: String) = s"$Path.webhook.$key"
      def string(key: String): Result[String] =
        if c.hasPath(s"webhook.$key") then
          Try(c.getString(s"webhook.$key")).toEither.left.map(_ => invalid(at(key), "must be a string"))
        else Left(invalid(at(key), "is missing"))
      for
        rawName <- if c.hasPath("webhook.name") then string("name") else Right("default")
        name    <- WebhookName.of(rawName).left.map(e => invalid(at("name"), e.message))
        url     <- string("url")
        secret  <- string("secret")
        allow <-
          if !c.hasPath("webhook.allowPrivateAddresses") then Right(false)
          else
            Try(c.getBoolean("webhook.allowPrivateAddresses")).toEither.left
              .map(_ => invalid(at("allowPrivateAddresses"), "must be true or false"))
        endpoint <- WebhookEndpoint.of(url, Secret(secret), allow).left.map { e =>
          val key = e.context.get("field").filter(_ == "url").fold("secret")(_ => "url")
          invalid(at(key), e.message)
        }
      yield Some(name -> endpoint)

  /** The `schedule` block's schedule, when it sets a `cron`. */
  private def scheduleOf(c: Config): Result[Option[ExampleSchedule]] =
    if !c.hasPath("schedule.cron") then Right(None)
    else
      def at(key: String) = s"$Path.schedule.$key"
      def string(key: String, default: String): Result[String] =
        if c.hasPath(s"schedule.$key") then
          Try(c.getString(s"schedule.$key")).toEither.left.map(_ => invalid(at(key), "must be a string"))
        else Right(default)
      for
        rawId   <- string("id", "example")
        id      <- ScheduleId.of(rawId).left.map(e => invalid(at("id"), e.message))
        rawCron <- string("cron", "")
        cron    <- CronExpression.parse(rawCron).left.map(e => invalid(at("cron"), e.message))
        rawZone <- string("zone", "UTC")
        zone    <- Try(ZoneId.of(rawZone)).toEither.left.map(_ => invalid(at("zone"), s"unknown zone id '$rawZone'"))
        query   <- string("query", "Scheduled check-in")
        _       <- Either.cond(query.trim.nonEmpty, (), invalid(at("query"), "must not be empty"))
        keepFor <-
          if !c.hasPath("schedule.keepFor") then Right(7.days)
          else
            Try(c.getDuration("schedule.keepFor").toNanos.nanos).toEither.left
              .map(e => invalid(at("keepFor"), e.getMessage))
              .flatMap(d => Either.cond(d > Duration.Zero, d, invalid(at("keepFor"), s"must be positive, was $d")))
      yield Some(ExampleSchedule(id, cron, zone, query, keepFor))

  /** The `relay` block's protection, or none when its `mode` is `off`. The key is never echoed in an error. */
  private def relayOf(c: Config): Result[Option[RelayProtection]] =
    def string(key: String): Result[Option[String]] =
      if !c.hasPath(s"relay.$key") then Right(None)
      else
        Try(c.getString(s"relay.$key")).toEither.left
          .map(_ => invalid(s"$Path.relay.$key", "must be text"))
          .map(text => Some(text.trim).filter(_.nonEmpty))
    string("mode").map(_.getOrElse("off").toLowerCase(Locale.ROOT)).flatMap {
      case "off"       => Right(None)
      case "plaintext" => Right(Some(RelayProtection.Plaintext))
      case "sealed" =>
        string("key")
          .flatMap(_.toRight(invalid(s"$Path.relay.key", "is missing: relay.mode is sealed (LLM4S_SERVICE_RELAY_KEY)")))
          .flatMap(EncryptionKey.fromBase64(KeyId("relay"), _).left.map(e => invalid(s"$Path.relay.key", e.message)))
          .map(key => Some(RelayProtection.Sealed(StaticKeySource(key))))
      // not repeated: it may be the key, set in the wrong variable
      case _ => Left(invalid(s"$Path.relay.mode", "must be off, sealed or plaintext"))
    }

  private def modelOf(raw: String): Result[AgentModel] =
    raw.trim.toLowerCase(Locale.ROOT) match
      case "demo"     => Right(AgentModel.Demo)
      case "provider" => Right(AgentModel.Provider)
      case _          => Left(invalid(s"$Path.agent.model", s"must be demo or provider, was '$raw'"))

  private def belowWriteTimeout(key: String, gap: FiniteDuration): Result[Unit] =
    Either.cond(
      withinWriteTimeout(gap),
      (),
      invalid(s"$Path.$key", s"must be at most $MaxSilence, half the server's write timeout ($WriteTimeout), was $gap")
    )

  private def invalid(path: String, why: String): ConfigurationError =
    ConfigurationError(s"Invalid $path: $why", List(path))
