package org.llm4s.agent.graph.sqlite

import org.llm4s.agent.testkit.{ ManualClock, WebhookOutboxContract }
import org.scalatest.flatspec.AnyFlatSpec

import java.time.Clock

/**
 * The SQLite store's webhook outbox passes the contract every outbox must pass (#2447), each case on a file of its own,
 * `sibling` opening another connection to it, as another process would.
 */
class SqliteWebhookOutboxContractSpec extends AnyFlatSpec with WebhookOutboxContract {

  private def stores(store: SqliteCheckpointer) =
    WebhookOutboxContract.Stores(store, store.runQueue, store.webhookOutbox)

  protected def newStores(clock: Clock): WebhookOutboxContract.Stores =
    stores(SqliteFiles.opened(SqliteFiles.fresh(), clock))

  override protected def sibling(
    current: WebhookOutboxContract.Stores,
    clock: ManualClock
  ): WebhookOutboxContract.Stores =
    current.checkpointer match {
      case sqlite: SqliteCheckpointer => stores(SqliteFiles.opened(sqlite.path, clock))
      case other                      => fail(s"not a SqliteCheckpointer: $other")
    }
}
