package org.llm4s.agent.service

import org.llm4s.agent.AgentId
import org.llm4s.agent.graph.{ InMemoryCheckpointer, ThreadId }
import org.scalatest.{ EitherValues, OptionValues }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration.*

/**
 * What the in-memory webhook outbox does beyond `WebhookOutboxContract` (#2447): a second write for one entry, which no
 * run queue asks for, is skipped, where the SQL stores' unique index fails it.
 */
class InMemoryWebhookOutboxSpec extends AnyFlatSpec with Matchers with EitherValues with OptionValues:

  "InMemoryWebhookOutbox" should "keep an entry's first delivery and write nothing when asked for a second" in {
    val store = InMemoryCheckpointer()
    val agent = AgentId.of("outbox-spec").value
    val hook  = WebhookName.of("orders.closed").value
    store.runQueue.submit(Submission(ThreadId("twice"), agent, QueuedInput.query("q")).withWebhook(hook)).value
    val lease = store.runQueue.take(TakeRequest("worker", Set(agent), 30.seconds)).value.value.lease
    val entry = store.runQueue.close(lease, EntryOutcome.Done(None, None)).value
    val first = store.webhookOutbox.delivery(None, entry.id).value.value

    store.webhookOutbox.closed(entry)

    store.webhookOutbox.delivery(None, entry.id).value.value shouldBe first
    store.webhookOutbox.take("dispatcher", 30.seconds, 10).value.map(_.delivery.id) shouldBe Vector(first.id)
  }
