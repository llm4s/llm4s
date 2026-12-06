package org.llm4s.agent.testkit

import org.llm4s.agent.graph.InMemoryCheckpointer
import org.scalatest.flatspec.AnyFlatSpec

import java.time.Clock

/** The reference store's webhook outbox passes the contract every outbox must pass (#2447); it is the first to. */
class InMemoryWebhookOutboxContractSpec extends AnyFlatSpec with WebhookOutboxContract {
  protected def newStores(clock: Clock): WebhookOutboxContract.Stores = {
    val store = InMemoryCheckpointer(clock)
    WebhookOutboxContract.Stores(store, store.runQueue, store.webhookOutbox)
  }
}
