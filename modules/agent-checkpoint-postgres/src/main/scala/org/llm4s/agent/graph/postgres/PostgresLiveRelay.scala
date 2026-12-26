package org.llm4s.agent.graph.postgres

import org.llm4s.agent.encryption.EncryptingLiveRelay
import org.llm4s.agent.graph.*
import org.llm4s.agent.graph.spi.CheckpointerSettings
import org.llm4s.agent.metrics.RelayMetrics
import org.llm4s.annotation.Experimental
import org.llm4s.error.ValidationError
import org.llm4s.metrics.MetricsCollector
import org.llm4s.security.Secret
import org.llm4s.types.Result
import org.postgresql.{ Driver, PGNotification }
import org.slf4j.LoggerFactory

import java.sql.{ Connection, DriverManager }
import java.util.Properties
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.*
import scala.util.Try

/**
 * A [[org.llm4s.agent.graph.LiveRelay LiveRelay]] over PostgreSQL's `LISTEN`/`NOTIFY` (RFC 0015, slice R3, #3458): the
 * live events of a run reach the subscriptions of every process that shares the database, with no other service.
 *
 * {{{
 * for
 *   store <- PostgresCheckpointer.open(url, user, password)
 *   relay <- PostgresLiveRelay.open(url, user, password, RelayProtection.Sealed(keys))
 * yield GraphRuntime(EncryptingCheckpointer(store, keys), relay = relay)
 * }}}
 *
 * '''Connections''': two of its own, outside the store's pool, each opened when it is first needed and again, after a
 * backoff, when it is lost: one listens on the channel `llm4s_live_<schema>`, the other sends. Both must reach the
 * primary: a hot standby refuses them, and behind a pooler that hands out a connection for each transaction (PgBouncer's
 * transaction mode) `LISTEN` succeeds and nothing ever arrives. The relay notices that it gets none of its own frames
 * back, logs a warning after [[PostgresRelaySettings.silenceWarn]] and counts `llm4s.relay.silent`.
 *
 * '''What it costs the store''': its frames share PostgreSQL's one notification queue with the store's commits, which
 * fail if it is full, so the relay sends nothing while it is fuller than [[PostgresRelaySettings.queueGuard]].
 *
 * '''What it loses''': a frame that finds no room, no connection or a crowded queue, one with a part missing, and all
 * that is sent while a listening connection is down. Each is live detail only: a subscriber is told how many events it
 * missed, and gets the durable ones from the store. What still waits when the relay is closed is dropped too, and not
 * counted. With a `RelaySettings.holdFor` of 0, a frame of more than one part can be lost while its parts arrive.
 */
@Experimental
final class PostgresLiveRelay private[postgres] (
  private[postgres] val channel: String,
  connect: String => Connection,
  callTimeout: FiniteDuration,
  val settings: RelaySettings,
  postgres: PostgresRelaySettings,
  override val metrics: MetricsCollector,
  nanoTime: () => Long
) extends LiveRelay:
  import PostgresLiveRelay.*

  private val counts        = new RelayMetrics(metrics)
  private val subscriptions = new RelaySubscriptions
  private val parts         = new RelayParts(settings.holdFor, RelayParts.longest(settings), nanoTime)

  /** Since when it has sent, while it listened, and heard none of it. */
  private val unheard = new AtomicReference[Option[Long]](None)
  private val warned  = new AtomicReference[Option[Long]](None)

  private val sender = new RelaySender(
    channel,
    () => connect(s"$ApplicationName-sender"),
    callTimeout,
    settings,
    postgres.queueGuard,
    counts,
    () => sending(),
    () => notSent(),
    nanoTime
  )

  private val listener = new ChannelListener(
    channel,
    () => connect(s"$ApplicationName-listener"),
    callTimeout,
    s"llm4s-relay-listen-$channel",
    new ChannelListener.Heard:
      def cannotListen(problem: String, forGood: Boolean): Unit =
        logger.warn(
          s"cannot listen on channel $channel${if forGood then "" else " for now"}, so no live event of another process arrives: $problem"
        )
      def listening(): Unit =
        unheard.set(None)
        logger.info(s"listening for live events on channel $channel")
      def notified(note: PGNotification): Unit = heard(note)
      def stopped(lost: Boolean): Unit =
        unheard.set(None)
        if lost then
          logger.warn(s"lost the connection listening on channel $channel; live events are missed until it is back")
  )

  /** Whether it is listening: until then nothing arrives. */
  private[postgres] def listening: Boolean = listener.listening

  /** The backend process ids of the listening and the sending connection, for tests that kill them. */
  private[postgres] def pids: (Option[Int], Option[Int]) = (listener.pid, sender.pid)

  def publish(frame: RelayFrame): Unit =
    // also with no subscription here: hearing its own frames is how it knows that they arrive
    listener.start()
    sender.offer(frame)

  def subscribe(threadId: ThreadId)(onFrame: RelayFrame => Unit): Result[RelaySubscription] =
    subscriptions.add(threadId)(onFrame).map { subscription =>
      listener.start()
      subscription
    }

  def close(): Unit =
    sender.close()
    listener.close()
    subscriptions.close()

  /** On the sending thread, before a frame is sent. */
  private def sending(): Unit =
    startedClock = false
    if listener.listening then clocked()

  /** On the sending thread, when what [[sending]] announced failed: it is not to be expected back. */
  private def notSent(): Unit = if startedClock then unheard.set(None)

  /** Whether the send under way started the clock of `unheard`. Only the sending thread uses it. */
  private var startedClock = false

  private def clocked(): Unit =
    val now = nanoTime()
    startedClock = unheard.compareAndSet(None, Some(now))
    if unheard.get.exists(since => now - since >= postgres.silenceWarn.toNanos) then
      val last = warned.get
      if last.forall(at => now - at >= ChannelListener.WarnEvery.toNanos) && warned.compareAndSet(last, Some(now)) then
        // before the collector, which is the application's code and may throw
        logger.warn(
          s"nothing that was sent on channel $channel for ${postgres.silenceWarn} came back, so live events probably reach nobody: " +
            "LISTEN does not work through a pooler that hands out a connection for each transaction"
        )
        counts.silent()

  /** On the listening thread. */
  private def heard(note: PGNotification): Unit =
    if sender.pid.contains(note.getPID) then unheard.set(None)
    RelayPart.parse(note.getParameter).filter(part => subscriptions.has(part.route)).foreach { part =>
      parts.add(part).foreach { text =>
        // how deep it is nested is checked by who reads it on; the parser itself does not recurse
        Try(ujson.read(text)).fold(
          _ => counts.rejected("seal"),
          envelope => subscriptions.give(RelayFrame(part.route, envelope))
        )
      }
    }

@Experimental
object PostgresLiveRelay:
  private val logger = LoggerFactory.getLogger(classOf[PostgresLiveRelay])

  /**
   * The relay for the store that `settings` describe, `llm4s.agent.checkpointer.postgres` as
   * `CheckpointerConfigLoader.open()` reads it: over the same database, login and schema. A `ConfigurationError` for
   * settings the store refuses too; otherwise as the other `open`, with the default bounds.
   */
  def open(
    settings: CheckpointerSettings,
    protection: RelayProtection,
    metrics: MetricsCollector
  ): Result[LiveRelay] =
    PostgresCheckpointerBackend.connection(settings).flatMap { c =>
      open(
        c.url,
        c.user,
        c.password,
        protection,
        c.config,
        RelaySettings.default,
        PostgresRelaySettings.default,
        metrics
      )
    }

  /** What `pg_stat_activity` shows its connections as, with `-listener` or `-sender` after it. */
  private[postgres] val ApplicationName: String = "llm4s-agent-live-relay"

  /**
   * The URLs that are shown to the driver, which logs one it cannot read, or repeats it in the error of each attempt to
   * connect, whatever password a mistake in it has put where: hosts with ports, one database, and parameters.
   */
  private val Readable =
    val host = """(?:[A-Za-z0-9._-]*|\[[0-9A-Fa-f:.]+\])(?::[0-9]{1,5})?"""
    raw"""jdbc:postgresql:(?://$host(?:,$host)*/[^/?]*|[^/?@]*)(?:\?[^?]*)?""".r

  /** A user or a password among a URL's parameters, well formed or not. `sslpassword`, a key file's, is another matter. */
  private val Login = """(?i)[?&;](?:user|password)=""".r

  /** The channel of the relays over `schema`. */
  private[postgres] def channelFor(schema: String): String = ChannelListener.channelFor("llm4s_live", schema)

  /**
   * A relay over the database at `jdbcUrl` (`jdbc:postgresql://host:port/database`), which the store's processes share.
   * A URL that holds the user or the password too is refused, as the driver would log some of those.
   * It connects when it is first used, so a database that cannot be reached is not an error here: frames are dropped, and
   * a warning logged, until it can be.
   *
   * @param protection what the frames are protected with; there is no default, as plain frames can be read, and sent, by
   *                   every role that can connect to the database
   * @param config the store's: its schema names the channel, and its connection and call timeouts bound the relay's own
   *               connections
   */
  def open(
    jdbcUrl: String,
    user: String,
    password: Secret,
    protection: RelayProtection,
    config: PostgresCheckpointerConfig = PostgresCheckpointerConfig.default,
    settings: RelaySettings = RelaySettings.default,
    postgres: PostgresRelaySettings = PostgresRelaySettings.default,
    metrics: MetricsCollector = MetricsCollector.noop
  ): Result[LiveRelay] =
    // no error repeats the URL, as it may hold a password after all
    if !jdbcUrl.startsWith("jdbc:postgresql:") then Left(ValidationError("jdbcUrl", "must start with jdbc:postgresql:"))
    else if Login.findFirstIn(jdbcUrl).isDefined then
      Left(ValidationError("jdbcUrl", "must not hold a user or a password: they are parameters of their own"))
    else if !Readable.matches(jdbcUrl) || Driver.parseURL(jdbcUrl, new Properties()) == null then
      Left(ValidationError("jdbcUrl", "is not of the form jdbc:postgresql://host:port/database?name=value&name=value"))
    else
      val relay = new PostgresLiveRelay(
        channelFor(config.schema),
        name =>
          val properties = new Properties()
          properties.setProperty("user", user)
          properties.setProperty("password", password.reveal)
          DriverManager.getConnection(jdbcUrl, PostgresCheckpointer.dedicated(properties, config, name))
        ,
        config.callTimeout,
        settings,
        postgres,
        metrics,
        () => System.nanoTime()
      )
      protection match
        case RelayProtection.Sealed(keys, sealing) => Right(EncryptingLiveRelay(relay, keys, sealing))
        case RelayProtection.Plaintext             => Right(relay)
