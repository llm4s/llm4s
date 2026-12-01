package org.llm4s.agent.testkit

import org.llm4s.agent.graph.InMemoryCheckpointer
import org.scalatest.flatspec.AnyFlatSpec

import java.time.Clock

/** The reference store's schedules pass the contract every schedule store must pass; it is the first to (#2446). */
class InMemoryScheduleStoreContractSpec extends AnyFlatSpec with ScheduleStoreContract {
  protected def newStores(clock: Clock): ScheduleStoreContract.Stores =
    ScheduleStoreContract.Stores(InMemoryCheckpointer(clock).scheduleStore)
}
