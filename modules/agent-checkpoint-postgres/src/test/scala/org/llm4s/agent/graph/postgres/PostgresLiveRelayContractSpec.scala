package org.llm4s.agent.graph.postgres

import org.llm4s.agent.graph.{ LiveRelay, RelaySettings, ThreadId }
import org.llm4s.agent.testkit.LiveRelayContract
import org.llm4s.metrics.MetricsCollector
import org.scalatest.flatspec.AnyFlatSpec

import scala.concurrent.duration.*

/** The relay contract over a fake server; `modules/it` runs it over a real one (#3458). */
class PostgresLiveRelayContractSpec extends AnyFlatSpec with LiveRelayContract {
  protected def newRelay(settings: RelaySettings): LiveRelay = {
    val server = new FakePostgres
    val relay = new PostgresLiveRelay(
      "chan",
      _ => server.connect(),
      5.seconds,
      settings,
      PostgresRelaySettings.default,
      MetricsCollector.noop,
      () => System.nanoTime()
    )
    // what is sent before it listens is lost, as the contract allows: the cases are about what comes after
    relay.subscribe(ThreadId("warm-up"))(_ => ()).foreach(_.cancel())
    eventually(relay.listening shouldBe true)
    relay
  }
}
