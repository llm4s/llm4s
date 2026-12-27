package org.llm4s.agent.graph.postgres

import org.llm4s.agent.graph.{ RelayFrame, RelayRoute, ThreadId }
import org.llm4s.agent.graph.spi.CheckpointerBackends
import org.llm4s.config.{ CheckpointerConfigLoader, ReferenceConfig, RuntimeConfigLoader }
import org.llm4s.it.tags.Docker
import org.llm4s.metrics.MetricsCollector
import org.scalatest.EitherValues
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{ Millis, Seconds, Span }

import java.util.concurrent.{ CountDownLatch, TimeUnit }
import scala.util.Using

/**
 * Stage 5 slice S5 (#2133, design 4.54): `llm4s.agent.checkpointer.kind = postgres` opens a working
 * `PostgresCheckpointer` on a real server, from the variables the module's `reference.conf` binds, in the schema the
 * configuration names; and a runtime is built over it with the configured policies.
 *
 * Tier 2 (`@Docker`): see [[PgCheckpointerDb]].
 */
@Docker
class PostgresCheckpointerBackendItSpec extends AnyFlatSpec with Matchers with EitherValues with Eventually {

  implicit override def patienceConfig: PatienceConfig =
    PatienceConfig(timeout = Span(10, Seconds), interval = Span(20, Millis))

  "kind = postgres" should "open the store the configuration describes, and close its pool with it" in {
    PgCheckpointerDb.require()
    val schema = PgCheckpointerDb.freshSchema()
    val source = ReferenceConfig.withEnv(
      s"llm4s.agent.checkpointer.postgres { schema = $schema, maxPoolSize = 2 }",
      Map(
        "LLM4S_CHECKPOINTER"                   -> "postgres",
        "LLM4S_CHECKPOINTER_POSTGRES_URL"      -> PgCheckpointerDb.jdbcUrl,
        "LLM4S_CHECKPOINTER_POSTGRES_USER"     -> PgCheckpointerDb.user,
        "LLM4S_CHECKPOINTER_POSTGRES_PASSWORD" -> PgCheckpointerDb.password
      )
    )
    val store = CheckpointerConfigLoader.open(source, CheckpointerBackends.discover()).value
    val pg    = store.checkpointer.asInstanceOf[PostgresCheckpointer]
    pg.schema shouldBe schema
    pg.config.maxPoolSize shouldBe 2
    store.checkpointer.latest(ThreadId("absent")).value shouldBe None
    RuntimeConfigLoader.runtime(source, store.checkpointer).isRight shouldBe true
    // the schema's queue, on the store's own pool: no queue setting repeats the connection
    store.runQueue.value shouldBe theSameInstanceAs(pg.runQueue)
    // and the schema's webhook outbox, which the queue's closes write (#2447)
    store.webhookOutbox.value shouldBe theSameInstanceAs(pg.webhookOutbox)
    store.runQueue.value.openEntries(None, ThreadId("absent")).value shouldBe empty
    // and its schedules (#2446)
    store.scheduleStore.value shouldBe theSameInstanceAs(pg.scheduleStore)
    store.scheduleStore.value
      .firings(None, org.llm4s.agent.service.ScheduleId.of("absent").toOption.get, 10)
      .value shouldBe empty
    // and a live relay over the same database and schema, from the same settings (#3458)
    val settings = CheckpointerConfigLoader.settings(source).value
    val relay    = PostgresLiveRelay.open(settings, RelayProtection.Plaintext, MetricsCollector.noop).value
    val other    = PgRelays.open(schema)
    Using.resource(new AutoCloseable { def close(): Unit = Seq(relay, other).foreach(_.close()) }) { _ =>
      val seen = new CountDownLatch(1)
      other.subscribe(ThreadId("t"))(_ => seen.countDown()).value
      eventually(PgRelays.over(other).listening shouldBe true)
      relay.publish(RelayFrame(RelayRoute.of(ThreadId("t")), ujson.Obj("events" -> ujson.Arr(0))))
      seen.await(10, TimeUnit.SECONDS) shouldBe true
    }
    store.close()
    pg.isClosed shouldBe true
    PgCheckpointerDb.dropSchema(schema)
  }
}
