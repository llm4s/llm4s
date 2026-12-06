package org.llm4s.agent.graph.sqlite

import org.llm4s.agent.testkit.{ ManualClock, ScheduleStoreContract }
import org.scalatest.Outcome
import org.scalatest.flatspec.AnyFlatSpec

import java.time.Clock
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * The SQLite store's schedules pass the contract every schedule store must pass (#2446), each case on a file of its
 * own, `reopen` closing the connection and opening the file again and `sibling` opening another connection to it, as
 * another process would: the claims and creates the contract races from many stores are decided by the file's write
 * lock.
 */
class SqliteScheduleStoreContractSpec extends AnyFlatSpec with ScheduleStoreContract {

  import SqliteScheduleStoreContractSpec.opened

  private def open(path: java.nio.file.Path, clock: Clock): ScheduleStoreContract.Stores = {
    val store = SqliteFiles.opened(path, clock)
    opened.add(store)
    ScheduleStoreContract.Stores(store.scheduleStore, Some(store))
  }

  private def fileOf(stores: ScheduleStoreContract.Stores): java.nio.file.Path =
    stores.resource match {
      case Some(sqlite: SqliteCheckpointer) => sqlite.path
      case other                            => fail(s"not a SqliteCheckpointer: $other")
    }

  protected def newStores(clock: Clock): ScheduleStoreContract.Stores = open(SqliteFiles.fresh(), clock)

  override protected def reopen(
    current: ScheduleStoreContract.Stores,
    clock: ManualClock
  ): ScheduleStoreContract.Stores = {
    val path = fileOf(current)
    closeExtra(current)
    open(path, clock)
  }

  override protected def sibling(
    current: ScheduleStoreContract.Stores,
    clock: ManualClock
  ): ScheduleStoreContract.Stores =
    open(fileOf(current), clock)

  "The SQLite schedule store" should "fail every call, now included, with StoreClosed once its store is closed" in {
    val store     = SqliteFiles.opened(SqliteFiles.fresh(), Clock.systemUTC())
    val schedules = store.scheduleStore
    schedules.now.isRight shouldBe true
    store.close()
    schedules.now.left.value shouldBe a[org.llm4s.agent.graph.GraphError.StoreClosed]
    schedules.due(scala.concurrent.duration.Duration(1, "minute"), 10).left.value shouldBe
      a[org.llm4s.agent.graph.GraphError.StoreClosed]
  }

  override def withFixture(test: NoArgTest): Outcome = {
    val outcome = super.withFixture(test)
    Iterator.continually(opened.poll()).takeWhile(_ != null).foreach(_.close())
    outcome
  }
}

/** The suite's state, kept out of the class: the contract's cases call the hooks while the suite is constructed. */
private object SqliteScheduleStoreContractSpec {
  val opened: ConcurrentLinkedQueue[SqliteCheckpointer] = new ConcurrentLinkedQueue[SqliteCheckpointer]()
}
