package org.llm4s.agent.testkit

import org.llm4s.agent.graph.{ InMemoryLiveRelay, LiveRelay, RelaySettings }
import org.scalatest.flatspec.AnyFlatSpec

/** The in-process relay passes the contract every relay must pass; it is the first to (#3458). */
class InMemoryLiveRelayContractSpec extends AnyFlatSpec with LiveRelayContract {
  protected def newRelay(settings: RelaySettings): LiveRelay = new InMemoryLiveRelay(settings)
}
