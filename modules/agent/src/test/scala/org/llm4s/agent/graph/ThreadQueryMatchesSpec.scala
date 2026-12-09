package org.llm4s.agent.graph

import org.llm4s.testutil.TestTimeLimit
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant

/** The two helpers every store builds a listing from: `ThreadQuery.matches` and `ThreadPage.of`. */
class ThreadQueryMatchesSpec extends AnyFlatSpec with TestTimeLimit with Matchers with EitherValues {

  private val at    = Instant.parse("2026-01-01T00:00:00Z")
  private val acme  = TenantId("acme")
  private val other = TenantId("other")

  private val thread =
    ThreadSummary(ThreadId("t1"), None, "assistant", ThreadStatus.Idle, "c1", ThreadMetadata.empty, at)

  private val rows = Vector("t1", "t2", "t3").map(id => thread.withThreadId(ThreadId(id)))

  private def metadata(entries: (String, String)*): ThreadMetadata = ThreadMetadata.of(entries.toMap).value

  "ThreadQuery.matches" should "match only threads of no tenant when the tenant is None" in {
    ThreadQuery(None).matches(thread) shouldBe true
    ThreadQuery(None).matches(thread.withTenantId(acme)) shouldBe false
  }

  it should "match only threads of the given tenant when the tenant is Some" in {
    val query = ThreadQuery(Some(acme))

    query.matches(thread.withTenantId(acme)) shouldBe true
    query.matches(thread.withTenantId(other)) shouldBe false
    query.matches(thread) shouldBe false
  }

  it should "filter by status" in {
    val query = ThreadQuery(None).withStatus(ThreadStatus.Idle)

    query.matches(thread) shouldBe true
    query.matches(thread.withStatus(ThreadStatus.Running)) shouldBe false
  }

  it should "filter by agent" in {
    val query = ThreadQuery(None).withAgent("assistant")

    query.matches(thread) shouldBe true
    query.matches(thread.withAgent("researcher")) shouldBe false
  }

  it should "require every metadata entry of the query, allowing others on the thread" in {
    val query = ThreadQuery(None).withMetadata(metadata("env" -> "prod", "team" -> "core"))

    query.matches(thread.withMetadata(metadata("env" -> "prod", "team" -> "core", "user" -> "u1"))) shouldBe true
    query.matches(thread.withMetadata(metadata("env" -> "prod"))) shouldBe false
    query.matches(thread.withMetadata(metadata("env" -> "prod", "team" -> "web"))) shouldBe false
  }

  it should "include a thread updated exactly at updatedSince" in {
    val query = ThreadQuery(None).withUpdatedSince(at)

    query.matches(thread) shouldBe true
    query.matches(thread.withUpdatedAt(at.minusMillis(1))) shouldBe false
  }

  it should "exclude a thread updated exactly at updatedBefore" in {
    val query = ThreadQuery(None).withUpdatedBefore(at)

    query.matches(thread) shouldBe false
    query.matches(thread.withUpdatedAt(at.minusMillis(1))) shouldBe true
  }

  "Each ThreadQuery setter" should "change only its own field" in {
    val base   = ThreadQuery(None)
    val meta   = metadata("env" -> "prod")
    val cursor = ThreadCursor(at, ThreadId("t1"))

    base.withTenantId(acme) shouldBe ThreadQuery(Some(acme))
    base.withTenantId(Some(acme)) shouldBe ThreadQuery(Some(acme))
    base.withStatus(ThreadStatus.Idle) shouldBe ThreadQuery(None, status = Some(ThreadStatus.Idle))
    base.withStatus(Some(ThreadStatus.Idle)) shouldBe ThreadQuery(None, status = Some(ThreadStatus.Idle))
    base.withAgent("assistant") shouldBe ThreadQuery(None, agent = Some("assistant"))
    base.withAgent(Some("assistant")) shouldBe ThreadQuery(None, agent = Some("assistant"))
    base.withMetadata(meta) shouldBe ThreadQuery(None, metadata = meta)
    base.withUpdatedSince(at) shouldBe ThreadQuery(None, updatedSince = Some(at))
    base.withUpdatedSince(Some(at)) shouldBe ThreadQuery(None, updatedSince = Some(at))
    base.withUpdatedBefore(at) shouldBe ThreadQuery(None, updatedBefore = Some(at))
    base.withUpdatedBefore(Some(at)) shouldBe ThreadQuery(None, updatedBefore = Some(at))
    base.withAfter(cursor) shouldBe ThreadQuery(None, after = Some(cursor))
    base.withAfter(Some(cursor)) shouldBe ThreadQuery(None, after = Some(cursor))
    base.withLimit(7) shouldBe ThreadQuery(None, limit = 7)
    base.withOldestFirst(true) shouldBe ThreadQuery(None, oldestFirst = true)
  }

  "ThreadPage.of" should "give no next cursor for fewer rows than the limit" in {
    ThreadPage.of(rows.take(1), 2) shouldBe ThreadPage(rows.take(1), None)
  }

  it should "give no next cursor for exactly limit rows" in {
    ThreadPage.of(rows.take(2), 2) shouldBe ThreadPage(rows.take(2), None)
  }

  it should "drop the extra row and point next at the last kept thread" in {
    ThreadPage.of(rows, 2) shouldBe ThreadPage(rows.take(2), Some(rows(1).cursor))
  }

  it should "refuse a limit below 1, naming it" in {
    for limit <- List(0, -1) do
      val error = intercept[IllegalArgumentException](ThreadPage.of(rows.take(1), limit))
      error.getMessage should include(s"was $limit")
  }
}
