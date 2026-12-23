package org.llm4s.agent.memory

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

/**
 * The rule the SQL-backed stores share: SQL may narrow the rows a filter reads, but only by a condition that no
 * row `matches` accepts can fail, and `matches` decides whatever the SQL could not express exactly.
 */
class FilterSupportSpec extends AnyFlatSpec with Matchers {

  import FilterSupport.{ ceilMillis, jsonPath, narrow, preceding, readsEmbedding, timeRange, Sql }

  private val entity = MemoryFilter.ByEntity(EntityId("e1"))
  private val task   = MemoryFilter.ByType(MemoryType.Task)
  private val custom = MemoryFilter.Custom(_ => true)
  // A leaf SQL cannot express exactly: the store reads rows and lets `matches` decide.
  private val loose = MemoryFilter.ContentContains("x")

  private val leaf: MemoryFilter => Option[Sql] = {
    case MemoryFilter.ByEntity(e) => Some(Sql("entity_id = ?", Seq(e.value)))
    case MemoryFilter.ByType(t)   => Some(Sql("memory_type = ?", Seq(t.name)))
    case _                        => None
  }

  "narrow" should "express All as no restriction, exactly" in {
    val n = narrow(MemoryFilter.All)(leaf)
    n.sql shouldBe None
    n.exact shouldBe true
  }

  it should "express None as a condition no row satisfies, exactly" in {
    val n = narrow(MemoryFilter.None)(leaf)
    n.sql shouldBe Some(Sql("1 = 0", Seq.empty))
    n.exact shouldBe true
  }

  it should "never ask a store to translate a Custom, and read every row for it" in {
    val asked = new AtomicInteger(0)
    val n = narrow(custom) { f =>
      asked.incrementAndGet(); leaf(f)
    }
    n.sql shouldBe None
    n.exact shouldBe false
    asked.get shouldBe 0
  }

  it should "use the leaf's SQL as is, and call it exact" in {
    val n = narrow(entity)(leaf)
    n.sql shouldBe Some(Sql("entity_id = ?", Seq("e1")))
    n.exact shouldBe true
  }

  it should "treat a leaf the store cannot express as a read with no narrowing, decided by `matches`" in {
    val n = narrow(loose)(leaf)
    n.sql shouldBe None
    n.exact shouldBe false
  }

  it should "keep the narrowing conjunct of an And that contains a Custom, left or right" in {
    val left  = narrow(MemoryFilter.And(entity, custom))(leaf)
    val right = narrow(MemoryFilter.And(custom, entity))(leaf)
    left.sql shouldBe Some(Sql("entity_id = ?", Seq("e1")))
    right.sql shouldBe Some(Sql("entity_id = ?", Seq("e1")))
    left.exact shouldBe false
    right.exact shouldBe false
  }

  it should "join the two sides of an exact And and Or, keeping the parameters in order" in {
    narrow(MemoryFilter.And(entity, task))(leaf) shouldBe
      FilterSupport.Narrowing(Some(Sql("(entity_id = ?) AND (memory_type = ?)", Seq("e1", "task"))), exact = true)
    narrow(MemoryFilter.Or(task, entity))(leaf) shouldBe
      FilterSupport.Narrowing(Some(Sql("(memory_type = ?) OR (entity_id = ?)", Seq("task", "e1"))), exact = true)
  }

  it should "not narrow an Or when one side cannot be narrowed: the other side's rows are not the only ones" in {
    val n = narrow(MemoryFilter.Or(entity, custom))(leaf)
    n.sql shouldBe None
    n.exact shouldBe false
  }

  it should "treat an Or with an unrestricted side as unrestricted, and exact when both sides are" in {
    val n = narrow(MemoryFilter.Or(entity, MemoryFilter.All))(leaf)
    n.sql shouldBe None
    n.exact shouldBe true
  }

  it should "negate an exact filter" in {
    val n = narrow(MemoryFilter.Not(entity))(leaf)
    n.sql shouldBe Some(Sql("NOT (entity_id = ?)", Seq("e1")))
    n.exact shouldBe true
  }

  it should "negate All to a condition no row satisfies" in {
    narrow(MemoryFilter.Not(MemoryFilter.All))(leaf) shouldBe
      FilterSupport.Narrowing(Some(Sql("1 = 0", Seq.empty)), exact = true)
  }

  it should "not narrow through a Not of an inexact filter: the complement of a superset is a subset" in {
    // And(entity, custom) is a subset of entity, so NOT(entity) would drop rows that `Not(And(...))` accepts
    narrow(MemoryFilter.Not(MemoryFilter.And(entity, custom)))(leaf) shouldBe FilterSupport.Narrowing(
      None,
      exact = false
    )
    narrow(MemoryFilter.Not(loose))(leaf) shouldBe FilterSupport.Narrowing(None, exact = false)
    narrow(MemoryFilter.Not(MemoryFilter.Or(task, custom)))(leaf) shouldBe FilterSupport.Narrowing(None, exact = false)
  }

  it should "stay inexact all the way up from an inexact leaf, and exact when everything is exact" in {
    narrow(MemoryFilter.And(task, MemoryFilter.Or(entity, loose)))(leaf).exact shouldBe false
    narrow(MemoryFilter.And(task, MemoryFilter.Or(entity, task)))(leaf).exact shouldBe true
  }

  "readsEmbedding" should "be false for a filter that holds no Custom" in {
    readsEmbedding(MemoryFilter.All) shouldBe false
    readsEmbedding(entity) shouldBe false
    readsEmbedding(MemoryFilter.ByTimeRange(after = Some(Instant.EPOCH))) shouldBe false
    readsEmbedding(MemoryFilter.And(entity, MemoryFilter.Or(task, MemoryFilter.Not(loose)))) shouldBe false
  }

  it should "be true for a Custom, alone or nested in And, Or (either side) and Not" in {
    readsEmbedding(custom) shouldBe true
    readsEmbedding(MemoryFilter.And(custom, entity)) shouldBe true
    readsEmbedding(MemoryFilter.And(entity, custom)) shouldBe true
    readsEmbedding(MemoryFilter.Or(custom, entity)) shouldBe true
    readsEmbedding(MemoryFilter.Or(entity, custom)) shouldBe true
    readsEmbedding(MemoryFilter.Not(custom)) shouldBe true
    readsEmbedding(MemoryFilter.Not(MemoryFilter.And(entity, MemoryFilter.Or(task, custom)))) shouldBe true
  }

  "timeRange" should "restrict nothing when neither bound is set" in {
    timeRange(None, None) shouldBe Sql("1 = 1", Seq.empty)
  }

  it should "keep a whole-millisecond bound as it is, on either side" in {
    timeRange(Some(Instant.ofEpochMilli(1000)), None) shouldBe Sql("timestamp >= ?", Seq(1000L))
    timeRange(None, Some(Instant.ofEpochMilli(2000))) shouldBe Sql("timestamp <= ?", Seq(2000L))
  }

  it should "round a sub-millisecond `after` up to the next millisecond and truncate a sub-millisecond `before`" in {
    timeRange(Some(Instant.ofEpochMilli(1000).plusNanos(1)), None) shouldBe Sql("timestamp >= ?", Seq(1001L))
    timeRange(None, Some(Instant.ofEpochMilli(2000).plusNanos(999999))) shouldBe Sql("timestamp <= ?", Seq(2000L))
  }

  it should "join both bounds with AND, the lower bound's parameter first" in {
    timeRange(
      Some(Instant.ofEpochMilli(1000).plusNanos(1)),
      Some(Instant.ofEpochMilli(2000).plusNanos(999999))
    ) shouldBe Sql("timestamp >= ? AND timestamp <= ?", Seq(1001L, 2000L))
  }

  "preceding" should "give the keyset clause for a whole-millisecond instant, with the millisecond twice" in {
    preceding(Instant.ofEpochMilli(1500)) shouldBe
      Some(("(timestamp < ? OR (timestamp = ? AND id < ?))", Seq(1500L, 1500L)))
  }

  it should "give no clause for an instant with a sub-millisecond part, which no stored row has" in {
    preceding(Instant.ofEpochMilli(1500).plusNanos(1)) shouldBe None
    preceding(Instant.ofEpochMilli(1500).plusNanos(999999)) shouldBe None
  }

  "ceilMillis" should "leave a whole-millisecond instant unchanged" in {
    ceilMillis(Instant.EPOCH) shouldBe 0L
    ceilMillis(Instant.ofEpochMilli(1000)) shouldBe 1000L
    ceilMillis(Instant.ofEpochMilli(-1000)) shouldBe -1000L
  }

  it should "round an instant with a sub-millisecond part up to the next millisecond" in {
    ceilMillis(Instant.ofEpochSecond(0, 1)) shouldBe 1L
    ceilMillis(Instant.ofEpochMilli(1000).plusNanos(999999)) shouldBe 1001L
  }

  it should "round a negative instant up, towards zero" in {
    // 500 ns after -1 s is -999.9995 ms: `toEpochMilli` floors it to -1000, and the first millisecond not before it is -999
    ceilMillis(Instant.ofEpochSecond(-1, 500)) shouldBe -999L
  }

  "jsonPath" should "quote the key, so a `.` or `[` in it is part of the name and not a path step" in {
    jsonPath("name") shouldBe Some("$.\"name\"")
    jsonPath("a.b") shouldBe Some("$.\"a.b\"")
    jsonPath("x[0]") shouldBe Some("$.\"x[0]\"")
  }

  it should "give no path for a key it cannot quote: empty, or holding a quote, a backslash or a control character" in {
    jsonPath("") shouldBe None
    jsonPath("say \"hi\"") shouldBe None
    jsonPath("back\\slash") shouldBe None
    jsonPath("tab\there") shouldBe None
  }
}
