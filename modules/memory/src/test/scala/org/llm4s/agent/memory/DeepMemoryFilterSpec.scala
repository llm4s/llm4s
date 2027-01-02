package org.llm4s.agent.memory

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant

/**
 * A long chain of `And` or `Or`, as `MemoryFilter.all` and `MemoryFilter.any` build over a list, is matched and
 * narrowed without overflowing the stack (#4685).
 */
class DeepMemoryFilterSpec extends AnyFlatSpec with Matchers {

  private val Many = 10000

  private def memory(entity: String): Memory =
    Memory(MemoryId.generate(), s"about $entity", MemoryType.Entity, Map("entity_id" -> entity), Instant.EPOCH)

  private def entities(n: Int): Seq[MemoryFilter] = (0 until n).map(i => MemoryFilter.ByEntity(EntityId(s"e$i")))

  /** `body` on a thread with a 1 MB stack, as a server's worker may have; what it threw, if it threw, as a value. */
  private def onSmallStack[A](body: => A): Either[Throwable, A] = {
    @volatile var out: Either[Throwable, A] = Left(new IllegalStateException("did not run"))
    val worker = new Thread(
      null,
      () =>
        out =
          try Right(body)
          catch { case e: Throwable => Left(e) },
      "deep-memory-filter",
      1L << 20
    )
    worker.start()
    worker.join()
    out
  }

  private def value[A](result: Either[Throwable, A]): A = result.fold(e => fail(s"threw $e"), identity)

  /** How deep `filter` is, without recursion, so a filter that was not balanced fails a test rather than overflows. */
  private def depthOf(filter: MemoryFilter): Int = {
    var deepest = 0
    var pending = List(filter -> 1)
    while (pending.nonEmpty) {
      val (next, at) = pending.head
      pending = pending.tail
      deepest = math.max(deepest, at)
      next match {
        case MemoryFilter.And(l, r) => pending = (l -> (at + 1)) :: (r -> (at + 1)) :: pending
        case MemoryFilter.Or(l, r)  => pending = (l -> (at + 1)) :: (r -> (at + 1)) :: pending
        case MemoryFilter.Not(f)    => pending = (f -> (at + 1)) :: pending
        case _                      =>
      }
    }
    deepest
  }

  "MemoryFilter.any and all" should "match through a chain of 10,000 filters" in {
    val any = MemoryFilter.any(entities(Many)*)
    value(onSmallStack(any.matches(memory(s"e${Many - 1}")))) shouldBe true
    value(onSmallStack(any.matches(memory("other")))) shouldBe false
    val all = MemoryFilter.all((entities(1) ++ Seq.fill(Many)(MemoryFilter.HasMetadata("entity_id")))*)
    value(onSmallStack(all.matches(memory("e0")))) shouldBe true
    value(onSmallStack(all.matches(memory("e1")))) shouldBe false
    // a right-leaning chain, and one mixing Or and Not inside it
    val right = entities(Many).reduceRight(MemoryFilter.Or(_, _))
    value(onSmallStack(right.matches(memory("e5000")))) shouldBe true
    val mixed =
      entities(Many).reduce((l, r) => MemoryFilter.And(l, MemoryFilter.Or(r, MemoryFilter.Not(MemoryFilter.All))))
    value(onSmallStack(mixed.matches(memory("e0")))) shouldBe false
  }

  it should "test the filters of a chain left to right, stopping at the first that decides" in {
    val seen = scala.collection.mutable.Buffer.empty[Int]
    val probes = (0 until 5).map(i =>
      MemoryFilter.Custom { _ =>
        seen += i; i < 2
      }: MemoryFilter
    )
    MemoryFilter.all(probes*).matches(memory("e0")) shouldBe false
    seen.toList shouldBe List(0, 1, 2)
    seen.clear()
    MemoryFilter.any(probes.reverse*).matches(memory("e0")) shouldBe true
    seen.toList shouldBe List(4, 3, 2, 1)
  }

  it should "match through a run of 10,000 Nots" in {
    def nots(n: Int): MemoryFilter = (0 until n).foldLeft(MemoryFilter.All: MemoryFilter)((f, _) => MemoryFilter.Not(f))
    value(onSmallStack(nots(Many).matches(memory("e0")))) shouldBe true
    value(onSmallStack(nots(Many + 1).matches(memory("e0")))) shouldBe false
  }

  "MemoryFilter.balanced" should "return a shallow filter as it is, and a chain as a balanced tree of the same filters" in {
    val small =
      MemoryFilter.And(MemoryFilter.ByEntity(EntityId("a")), MemoryFilter.Or(MemoryFilter.All, MemoryFilter.None))
    MemoryFilter.balanced(small) shouldBe theSameInstanceAs(small)
    val chain    = MemoryFilter.any(entities(Many)*)
    val balanced = value(onSmallStack(MemoryFilter.balanced(chain)))
    depthOf(balanced) should be <= 15
    MemoryFilter.leaves(balanced) shouldBe MemoryFilter.leaves(chain)
  }

  "FilterSupport" should "narrow a chain of 10,000 filters to SQL, and read whether it reads embeddings" in {
    val leaf: MemoryFilter => Option[FilterSupport.Sql] = {
      case MemoryFilter.ByEntity(e) => Some(FilterSupport.Sql("entity = ?", Seq(e.value)))
      case _                        => None
    }
    val narrowing = value(onSmallStack(FilterSupport.narrow(MemoryFilter.any(entities(Many)*))(leaf)))
    narrowing.params should have size Many.toLong
    narrowing.needsMatches shouldBe false
    val withCustom = MemoryFilter.all((entities(Many) :+ MemoryFilter.Custom(_ => true))*)
    value(onSmallStack(FilterSupport.readsEmbedding(withCustom))) shouldBe true
    value(onSmallStack(FilterSupport.readsEmbedding(MemoryFilter.any(entities(Many)*)))) shouldBe false
  }

  "The in-memory and SQLite memory stores" should "recall by a chain of 3,000 entities" in {
    val stored = (0 until 20).map(i => memory(s"e$i"))
    // 3,000 entities, of which 10 are stored; a long statement fits SQLite's limit on its length
    val wanted =
      MemoryFilter.any(((0 until 10) ++ (1000 until 3990)).map(i => MemoryFilter.ByEntity(EntityId(s"e$i")))*)
    val inMemory = InMemoryStore.empty.storeAll(stored).fold(e => fail(e.message), identity)
    value(onSmallStack(inMemory.recall(wanted, 100))).fold(e => fail(e.message), identity) should have size 10
    val sqlite = SQLiteMemoryStore.inMemory().fold(e => fail(e.message), identity)
    val filled = sqlite.storeAll(stored).fold(e => fail(e.message), identity)
    val found  = value(onSmallStack(filled.recall(wanted, 100)))
    sqlite.close()
    found.fold(e => fail(e.message), identity).map(_.content).toSet shouldBe (0 until 10).map(i => s"about e$i").toSet
  }
}
