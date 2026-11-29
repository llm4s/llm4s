package org.llm4s.agent

import org.llm4s.agent.AgentFixture._
import org.llm4s.agent.graph._
import org.llm4s.testutil.TestTimeLimit
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * A commit whose outcome is unknown (#3262) is sent again by the runtime, with the id it gave it, and the store answers
 * a commit that landed with what it stored: a run whose every commit lands but reports `CommitOutcomeUnknown` once
 * ends as a clean run does, with no event twice and no conflict with its own checkpoint.
 */
class UnknownCommitOutcomeSpec extends AnyFlatSpec with TestTimeLimit with Matchers {

  private def agentOver(store: Checkpointer, answers: Int) =
    built(
      Agent
        .builder("assistant", ScriptedLLMClient.of((1 to answers).map(n => CompletionFixture.simple(s"answer $n"))*))
        .withRuntime(new GraphRuntime(store))
    )

  private def unknown(operation: String) =
    GraphError.CommitOutcomeUnknown("test store", operation, "the connection broke while the commit was in flight")

  /** Lands each commit, then reports its first attempt `CommitOutcomeUnknown`; a commit with no id passes through. */
  final private class LandsButUnknown(raw: Checkpointer) extends ForwardingCheckpointer(raw) {
    val seen       = ConcurrentHashMap.newKeySet[CommitId]()
    val anonymous  = new AtomicInteger(0)
    val reportedAt = new AtomicInteger(0)
    override def commit(threadId: ThreadId, commit: Commit) =
      commit.id match {
        case None => anonymous.incrementAndGet(); super.commit(threadId, commit)
        case Some(id) if seen.add(id) =>
          super.commit(threadId, commit).flatMap { _ =>
            reportedAt.incrementAndGet()
            Left(unknown("commit"))
          }
        case Some(_) => super.commit(threadId, commit)
      }
  }

  "A run whose every commit lands but reports an unknown outcome" should "end as a clean run, nothing doubled (#3262)" in {
    val raw    = new InMemoryCheckpointer
    val store  = new LandsButUnknown(raw)
    val agent  = agentOver(store, 2)
    val thread = ThreadId("unknown-outcomes")
    agent.run(thread, "turn 1").map(_.answer) shouldBe Right(Some("answer 1"))
    agent.run(thread, "turn 2").map(_.answer) shouldBe Right(Some("answer 2"))
    store.anonymous.get shouldBe 0
    store.reportedAt.get should be > 2

    val clean      = new InMemoryCheckpointer
    val cleanAgent = agentOver(clean, 2)
    cleanAgent.run(thread, "turn 1").map(_.answer) shouldBe Right(Some("answer 1"))
    cleanAgent.run(thread, "turn 2").map(_.answer) shouldBe Right(Some("answer 2"))

    val events = raw.eventsAfter(thread, 0L, 10000).fold(e => fail(e.message), identity)
    events.map(_.seq) shouldBe (1L to events.size.toLong).toVector
    val cleanEvents = clean.eventsAfter(thread, 0L, 10000).fold(e => fail(e.message), identity)
    events.map(_.event.getClass) shouldBe cleanEvents.map(_.event.getClass)
    raw.history(thread, None, 1000).fold(e => fail(e.message), identity).size shouldBe
      clean.history(thread, None, 1000).fold(e => fail(e.message), identity).size
  }

  "A commit that never lands" should "fail the run with CommitOutcomeUnknown once the retries are spent (#3262)" in {
    val raw      = new InMemoryCheckpointer
    val attempts = new AtomicInteger(0)
    val failing  = new java.util.concurrent.atomic.AtomicBoolean(false)
    val store = new ForwardingCheckpointer(raw) {
      override def commit(threadId: ThreadId, commit: Commit) =
        if (failing.get) { attempts.incrementAndGet(); Left(unknown("commit")) }
        else super.commit(threadId, commit)
    }
    val agent  = agentOver(store, 2)
    val thread = ThreadId("never-lands")
    agent.run(thread, "turn 1").map(_.answer) shouldBe Right(Some("answer 1"))
    failing.set(true)
    val refused = agent.run(thread, "turn 2")
    refused.isLeft shouldBe true
    refused.left.toOption.get.message should include("may or may not have applied")
    attempts.get shouldBe 1 + GraphRuntime.UnknownCommitRetries
  }
}
