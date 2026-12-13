package org.llm4s.agent.testkit

import org.llm4s.agent.graph.InMemoryCheckpointer
import org.llm4s.agent.service.{ InMemoryScheduleStore, Schedule }
import org.scalatest.flatspec.AnyFlatSpec

import java.time.Clock

/** The reference store's schedules pass the contract every schedule store must pass; it is the first to (#2446). */
class InMemoryScheduleStoreContractSpec extends AnyFlatSpec with ScheduleStoreContract {
  protected def newStores(clock: Clock): ScheduleStoreContract.Stores =
    ScheduleStoreContract.Stores(InMemoryCheckpointer(clock).scheduleStore)

  override protected def corruptSchedule(stores: ScheduleStoreContract.Stores, schedule: Schedule): Unit =
    stores.schedules match {
      case store: InMemoryScheduleStore =>
        store.corrupt(schedule.tenantId, schedule.id, "unknown zone id 'Mars/Olympus'")
      case other => fail(s"expected the in-memory store, got $other")
    }
}
