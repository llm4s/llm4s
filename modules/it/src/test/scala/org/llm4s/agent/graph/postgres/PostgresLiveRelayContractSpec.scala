package org.llm4s.agent.graph.postgres

import org.llm4s.agent.graph.{ LiveRelay, RelaySettings, ThreadId }
import org.llm4s.agent.metrics.AgentMetrics
import org.llm4s.agent.testkit.LiveRelayContract
import org.llm4s.it.tags.Docker
import org.llm4s.metrics.{ Metric, MetricsCollector, Outcome }
import org.llm4s.security.Secret
import org.scalatest.flatspec.AnyFlatSpec

import java.util.concurrent.ConcurrentHashMap
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/** The relay contract over a real PostgreSQL server (RFC 0015, slice R3). Tier 2 (`@Docker`): see [[PgCheckpointerDb]]. */
@Docker
class PostgresLiveRelayContractSpec extends AnyFlatSpec with LiveRelayContract {
  protected def newRelay(settings: RelaySettings): LiveRelay = {
    // the channel needs no schema, only its name
    val relay = PgRelays.open(PgCheckpointerDb.freshSchema(), settings = settings)
    // what is sent before it listens is lost, as the contract allows: the cases are about what comes after
    relay.subscribe(ThreadId("warm-up"))(_ => ()).foreach(_.cancel())
    eventually(PgRelays.over(relay).listening shouldBe true)
    relay
  }
}

/** Relays over the database of [[PgCheckpointerDb]]. */
private[postgres] object PgRelays {
  def open(
    schema: String,
    protection: RelayProtection = RelayProtection.Plaintext,
    settings: RelaySettings = RelaySettings.default
  ): LiveRelay = {
    PgCheckpointerDb.require()
    PostgresLiveRelay
      .open(
        PgCheckpointerDb.jdbcUrl,
        PgCheckpointerDb.user,
        Secret(PgCheckpointerDb.password),
        protection,
        PostgresCheckpointerConfig(schema = schema, callTimeout = 2.seconds),
        settings
      )
      .fold(e => throw new IllegalStateException(e.message), identity)
  }

  /** A relay opened with `RelayProtection.Plaintext`, as what it is. */
  def over(relay: LiveRelay): PostgresLiveRelay = relay match {
    case r: PostgresLiveRelay => r
    case other                => throw new IllegalStateException(s"not a PostgresLiveRelay: $other")
  }
}

/** Why the relay dropped what it dropped. */
final private[postgres] class RelayDrops extends MetricsCollector:
  private val counts = new ConcurrentHashMap[String, Double]()
  override def observeRequest(p: String, m: String, o: Outcome, d: FiniteDuration): Unit = ()
  override def addTokens(p: String, m: String, i: Long, o: Long): Unit                   = ()
  override def recordCost(p: String, m: String, c: Double): Unit                         = ()
  override def increment(metric: Metric.Counter, labels: Seq[String], amount: Double): Unit =
    if metric.name == AgentMetrics.RelayDropped.name then counts.merge(labels.mkString, amount, (a, b) => a + b): Unit

  /** Whether any were dropped since the last [[take]]. */
  def any: Boolean = !counts.isEmpty

  /** Since the last call, by reason. */
  def take(): String =
    val seen = counts.asScala.toVector.sorted.map((reason, n) => s"$reason=${n.toLong}")
    counts.clear()
    if seen.isEmpty then "none" else seen.mkString(",")
