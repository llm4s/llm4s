package org.llm4s.agent.graph.sqlite

import org.llm4s.agent.graph.Checkpointer
import org.llm4s.agent.testkit.KeyRotationContract
import org.scalatest.Outcome
import org.scalatest.flatspec.AnyFlatSpec

import java.time.Clock
import java.util.concurrent.ConcurrentLinkedQueue

/** Key rotation over the SQLite store (#3242): a rewrap re-seals a file's rows in place, so a retired key can go. */
class SqliteKeyRotationContractSpec extends AnyFlatSpec with KeyRotationContract {
  import SqliteKeyRotationContractSpec.opened

  protected def newStore(): Checkpointer = {
    val store = SqliteFiles.opened(SqliteFiles.fresh(), Clock.systemUTC())
    opened.add(store)
    store
  }

  override def withFixture(test: NoArgTest): Outcome = {
    val outcome = super.withFixture(test)
    Iterator.continually(opened.poll()).takeWhile(_ != null).foreach(_.close())
    outcome
  }
}

/** The suite's state, kept out of the class: the contract's cases are registered before its fields are set. */
private object SqliteKeyRotationContractSpec {
  val opened = new ConcurrentLinkedQueue[SqliteCheckpointer]()
}
