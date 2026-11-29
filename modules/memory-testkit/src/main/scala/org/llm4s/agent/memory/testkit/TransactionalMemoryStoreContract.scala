package org.llm4s.agent.memory.testkit

import org.llm4s.agent.memory._
import org.llm4s.annotation.Experimental
import org.llm4s.types.Result

import java.time.Instant
import java.util.concurrent.{ CyclicBarrier, Executors, TimeUnit }

/**
 * The contract every [[org.llm4s.agent.memory.TransactionalMemoryStore]] must meet (design §4.31, #3328, #3329), as a
 * ScalaTest suite: applied writes recorded with the write, fenced by the token per scope, and bounded by eviction in
 * the same transaction. Mix it into a spec and implement [[storeName]] and [[newStore]] (or [[withStore]], to release
 * the store afterwards).
 *
 * The cases:
 *
 *  - '''Applied writes.''' A write and its recorded outcome; a key applied again replays the outcome and writes
 *    nothing, even after what it stored was deleted; a replacement whose sources another writer already replaced
 *    writes nothing; `forgetApplied`; applied keys kept by `clear()`.
 *  - '''Fencing.''' A token older than its scope's newest refused by every operation, changing nothing.
 *  - '''Eviction.''' Beyond `maxMemories` and `maxBytes`, lowest importance first (none counts as 0.5), then oldest,
 *    then by id (its UTF-8 bytes, as recall orders ids); with an owner, only the owner's memories counted and evicted.
 *  - '''Eviction against concurrent writers''' (#3328), on two handles of one storage ([[withSecondHandle]]): a
 *    memory another handle makes important while a write evicts is either evicted before that write lands - and then
 *    the other handle's update fails - or kept; never evicted after it.
 *
 * A store with a known defect lists the case in `knownFailures` with its issue; one that cannot run a case lists it
 * in `unsupported` (see [[MemoryContractCases]]).
 */
@Experimental
trait TransactionalMemoryStoreContract extends MemoryContractCases {

  /** A fresh, empty store. */
  protected def newStore(): TransactionalMemoryStore

  /** Names the store in the suite's output. */
  protected def storeName: String

  /** Runs `body` on a fresh store, then releases it. */
  protected def withStore[A](body: TransactionalMemoryStore => A): A = body(newStore())

  /**
   * Runs `body` on a second handle on `store`'s storage - another instance over the same file, table or server, as a
   * second process would open it - then releases that handle. The concurrency cases write through both handles at
   * once. A store that is a value, which no second handle can share (`InMemoryStore`), keeps this default, which
   * cancels those cases.
   */
  protected def withSecondHandle[A](store: TransactionalMemoryStore)(body: TransactionalMemoryStore => A): A =
    cancel(s"$storeName has no second handle on its storage")

  /** How many times each concurrency case races its two writers. */
  protected def concurrencyRounds: Int = 20

  /** Registers a case run on a fresh store. */
  private def storeCase(name: String)(body: TransactionalMemoryStore => Any): Unit =
    contractCase(name)(withStore(body))

  private val scopeA = "scope-a"
  private val scopeB = "scope-b"
  private val big    = MemoryBounds(1000, 1L << 30)

  private def key(value: String, scope: String = scopeA) = AppliedWriteKey(scope, value)

  private def memory(content: String, importance: Option[Double] = None, at: Long = 0L): Memory =
    Memory(
      MemoryId.generate(),
      content,
      MemoryType.Conversation,
      timestamp = Instant.ofEpochSecond(1_700_000_000L + at),
      importance = importance
    )

  private def contents(store: MemoryStore): Vector[String] =
    store.recall(MemoryFilter.All, Int.MaxValue).value.map(_.content).toVector.sorted

  private def applied(
    store: TransactionalMemoryStore,
    k: AppliedWriteKey,
    token: Long,
    add: Seq[Memory],
    remove: Seq[MemoryId] = Nil,
    bounds: MemoryBounds = big
  ): (TransactionalMemoryStore, AppliedWrite) = store.applyAtomically(k, token, add, remove, bounds).value

  behavior.of(s"A transactional memory store ($storeName)")

  storeCase("apply a write and record its outcome") { s0 =>
    val m         = memory("one")
    val (s1, out) = applied(s0, key("k"), 1, Seq(m))
    out shouldBe AppliedWrite(Vector(m.id), Vector.empty, 0)
    contents(s1) shouldBe Vector("one")
    s1.appliedWrite(key("k"), 1).value._2 shouldBe Some(out)
    s1.appliedWriteCount.value shouldBe 1
  }

  storeCase("return the recorded outcome for a key already applied, and write nothing") { s0 =>
    val (s1, first)  = applied(s0, key("k"), 1, Seq(memory("one")))
    val (s2, second) = applied(s1, key("k"), 1, Seq(memory("other")), Nil)
    second shouldBe first
    contents(s2) shouldBe Vector("one")
  }

  storeCase("never re-insert a memory deleted after its write was applied") { s0 =>
    val m         = memory("one")
    val (s1, out) = applied(s0, key("record"), 1, Seq(m))
    // another writer consolidates it away
    val summary     = memory("summary")
    val (s2, _)     = applied(s1, key("consolidate", scopeB), 1, Seq(summary), Seq(m.id))
    val (s3, again) = applied(s2, key("record"), 1, Seq(m))
    again shouldBe out
    contents(s3) shouldBe Vector("summary")
  }

  storeCase("replace what it names, and report what it deleted") { s0 =>
    val a         = memory("a")
    val c         = memory("c")
    val (s1, _)   = applied(s0, key("add"), 1, Seq(a, c))
    val (s2, out) = applied(s1, key("swap"), 1, Seq(memory("b")), Seq(a.id, c.id, a.id))
    out.removed.toSet shouldBe Set(a.id, c.id)
    contents(s2) shouldBe Vector("b")
  }

  storeCase("write nothing for a replacement whose sources another writer already replaced") { s0 =>
    val a       = memory("a")
    val b       = memory("b")
    val (s1, _) = applied(s0, key("add"), 1, Seq(a, b))
    // two writers summarise the same pair; the first replaces it, the second finds it gone
    val (s2, first)  = applied(s1, key("first", scopeA), 1, Seq(memory("summary 1")), Seq(a.id, b.id))
    val (s3, second) = applied(s2, key("second", scopeB), 1, Seq(memory("summary 2")), Seq(a.id, b.id))
    first.added should have size 1
    second shouldBe AppliedWrite(Vector.empty, Vector.empty, 0)
    contents(s3) shouldBe Vector("summary 1")
    // and its replay returns that outcome
    applied(s3, key("second", scopeB), 1, Seq(memory("summary 2")), Seq(a.id, b.id))._2 shouldBe second
  }

  storeCase("keep two keys of one write apart") { s0 =>
    val (s1, _) = applied(s0, key("one"), 1, Seq(memory("one")))
    val (s2, _) = applied(s1, key("two"), 1, Seq(memory("two")))
    contents(s2) shouldBe Vector("one", "two")
    s2.appliedWriteCount.value shouldBe 2
  }

  storeCase("forget an applied key, so the key applies again") { s0 =>
    val (s1, _) = applied(s0, key("k"), 1, Seq(memory("one")))
    val s2      = s1.forgetApplied(key("k"), 1).value
    s2.appliedWriteCount.value shouldBe 0
    s2.appliedWrite(key("k"), 1).value._2 shouldBe None
    val (s3, _) = applied(s2, key("k"), 1, Seq(memory("two")))
    contents(s3) shouldBe Vector("one", "two")
    s3.forgetApplied(key("never"), 1).isRight shouldBe true
  }

  storeCase("refuse every operation with a token older than the scope's newest, changing nothing") { s0 =>
    val (s1, _) = applied(s0, key("k"), 5, Seq(memory("one")))
    s1.applyAtomically(key("other"), 4, Seq(memory("stale")), Nil, big).isLeft shouldBe true
    s1.applyAtomically(key("k"), 4, Nil, Nil, big).isLeft shouldBe true
    s1.appliedWrite(key("k"), 4).isLeft shouldBe true
    s1.forgetApplied(key("k"), 4).isLeft shouldBe true
    contents(s1) shouldBe Vector("one")
    s1.appliedWriteCount.value shouldBe 1
    // the same or a newer token goes ahead, and a newer one fences the older out from then on
    val (s2, _) = applied(s1, key("other"), 5, Seq(memory("two")))
    val s3      = s2.forgetApplied(key("k"), 7).value
    s3.appliedWrite(key("other"), 6).isLeft shouldBe true
    // another scope keeps its own newest token
    val (s4, _) = applied(s3, key("b", scopeB), 1, Seq(memory("three")))
    contents(s4) shouldBe Vector("one", "three", "two")
  }

  storeCase("fence a read: a token that read the outcome raises the scope's newest") { s0 =>
    val (s1, _) = applied(s0, key("k"), 1, Seq(memory("one")))
    val s2      = s1.appliedWrite(key("k"), 3).value._1
    s2.forgetApplied(key("k"), 2).isLeft shouldBe true
  }

  storeCase("evict beyond maxMemories in the same write: lowest importance first, then oldest") { s0 =>
    val bounds  = MemoryBounds(maxMemories = 3)
    val low     = memory("low", Some(0.1), at = 10)
    val old     = memory("old", Some(0.5), at = 1)
    val none    = memory("none", None, at = 5) // counts as 0.5, newer than `old`
    val high    = memory("high", Some(0.9), at = 0)
    val (s1, a) = applied(s0, key("a"), 1, Seq(low, old, none, high), Nil, bounds)
    a.evicted shouldBe 1
    contents(s1) shouldBe Vector("high", "none", "old")
    val (s2, b) = applied(s1, key("b"), 1, Seq(memory("new", Some(0.5), at = 20)), Nil, bounds)
    b.evicted shouldBe 1
    contents(s2) shouldBe Vector("high", "new", "none")
    s2.count().value shouldBe 3
  }

  storeCase("evict beyond maxBytes") { s0 =>
    val bounds  = MemoryBounds(maxMemories = 100, maxBytes = 25)
    val (s1, _) = applied(s0, key("a"), 1, Seq(memory("0123456789", at = 1), memory("abcdefghij", at = 2)), Nil, bounds)
    contents(s1) shouldBe Vector("0123456789", "abcdefghij")
    val (s2, b) = applied(s1, key("b"), 1, Seq(memory("ABCDEFGHIJ", at = 3)), Nil, bounds)
    b.evicted shouldBe 1
    contents(s2) shouldBe Vector("ABCDEFGHIJ", "abcdefghij")
  }

  // #3034: a writer bounds what it wrote, never what someone else stored in the same store
  storeCase("with an owner, count and evict only the owner's memories") { s0 =>
    val bounds = MemoryBounds(maxMemories = 2).withOwner("writer", "me")
    val mine   = (m: Memory) => m.withMetadata(Map("writer" -> "me"))
    val loaded = (1 to 5).map(i => memory(s"loaded $i", None, at = i.toLong))
    val s1     = s0.storeAll(loaded).value.asInstanceOf[TransactionalMemoryStore]
    val (s2, a) =
      applied(s1, key("a"), 1, Seq(mine(memory("mine 1", at = 10)), mine(memory("mine 2", at = 11))), Nil, bounds)
    a.evicted shouldBe 0
    val (s3, b) = applied(s2, key("b"), 1, Seq(mine(memory("mine 3", at = 12))), Nil, bounds)
    b.evicted shouldBe 1
    contents(s3) shouldBe (loaded.map(_.content) ++ Vector("mine 2", "mine 3")).sorted
    bounds.counts(Map("writer" -> "me")) shouldBe true
    bounds.counts(Map("writer" -> "you")) shouldBe false
    MemoryBounds().counts(Map.empty) shouldBe true
  }

  storeCase("keep applied keys when the store is cleared") { s0 =>
    val (s1, out) = applied(s0, key("k"), 1, Seq(memory("one")))
    val s2        = s1.clear().value.asInstanceOf[TransactionalMemoryStore]
    s2.appliedWrite(key("k"), 1).value._2 shouldBe Some(out)
    s2.applyAtomically(key("k"), 0, Nil, Nil, big).isLeft shouldBe true
  }

  storeCase("replace atomically: the added memories in, the removed ones out") { s0 =>
    val a  = memory("a")
    val b  = memory("b")
    val s1 = s0.storeAll(Seq(a, b)).value
    val s2 = s1.replace(Seq(memory("ab")), Seq(a.id, b.id)).value
    contents(s2) shouldBe Vector("ab")
  }

  storeCase("store a repeated id once, as its last occurrence") { s0 =>
    val m       = memory("first")
    val (s1, a) = applied(s0, key("k"), 1, Seq(m, m.copy(content = "second")))
    a.added shouldBe Vector(m.id)
    contents(s1) shouldBe Vector("second")
  }

  storeCase("evict memories of one importance and time by id, smallest UTF-8 bytes first") { s0 =>
    val at = Instant.ofEpochSecond(1_700_000_000L)
    // By UTF-16 code units "😀" sorts before "～"; by UTF-8 bytes, as SQL orders them, after it
    val tied = Seq("b", "～", "😀", "a").map(id => Memory(MemoryId(id), id, MemoryType.Task, Map.empty, at, Some(0.5)))
    val (s1, a) = applied(s0, key("tie"), 1, tied, Nil, MemoryBounds(maxMemories = 1))
    a.evicted shouldBe 3
    s1.recall(MemoryFilter.All, 10).value.map(_.id.value) shouldBe Seq("😀")
  }

  // ===== Eviction against concurrent writers (#3328) =====

  /**
   * `rounds` races: each puts `seed` in the store, then runs `evict` on `store` and `other` on the second handle at
   * once - released together by a barrier, never by sleeping - and checks the outcome with `check`.
   */
  private def race[B](name: String)(other: (TransactionalMemoryStore, Memory) => Result[B])(
    check: (TransactionalMemoryStore, Memory, AppliedWrite, Result[B]) => Any
  ): Unit =
    storeCase(name) { store =>
      withSecondHandle(store) { second =>
        val pool = Executors.newFixedThreadPool(2)
        MemoryContractCases.after(pool.shutdownNow(): Unit) {
          (1 to concurrencyRounds).foreach { round =>
            ok(store.clear())
            // four memories within the bound; `victim`, the oldest of the least important, ranks first for eviction
            val seed   = (1 to 4).map(i => memory(s"seed $i", Some(0.2), at = i.toLong))
            val victim = seed.head
            ok(store.storeAll(seed))
            val barrier = new CyclicBarrier(2)
            val evicting = pool.submit { () =>
              barrier.await()
              store.applyAtomically(
                key(s"race-$round"),
                1,
                Seq(memory(s"new $round", Some(0.3), at = 10)),
                Nil,
                MemoryBounds(maxMemories = 4)
              )
            }
            val racing = pool.submit { () =>
              barrier.await()
              other(second, victim)
            }
            val written = evicting.get(60, TimeUnit.SECONDS)
            val raced   = racing.get(60, TimeUnit.SECONDS)
            withClue(s"round $round: ")(check(store, victim, ok(written)._2, raced))
          }
        }
      }
    }

  race("never evict a memory that a concurrent update made important")((second, victim) =>
    second.update(victim.id, _.withImportance(1.0))
  ) { (store, victim, write, updated) =>
    write.evicted shouldBe 1
    // Either the update came first, and the write evicted another memory, or the write did, and the update found
    // nothing to update: never an update that succeeded on a memory the write then evicted
    val kept = ok(store.get(victim.id))
    if (updated.isRight) kept.flatMap(_.importance) shouldBe Some(1.0)
    else kept shouldBe None
    ok(store.count()) shouldBe 4L
  }

  race("never evict a memory that a concurrent store replaced with an important one")((second, victim) =>
    second.store(victim.withImportance(1.0))
  ) { (store, victim, write, stored) =>
    ok(stored)
    write.evicted shouldBe 1
    // Either the store came first, and the write evicted another memory, or the write did, and the store put the
    // memory back: it is there, important, either way
    ok(store.get(victim.id)).flatMap(_.importance) shouldBe Some(1.0)
    ok(store.count()) should (be(4L).or(be(5L)))
  }

  registerConsistencyCheck("TransactionalMemoryStoreContract")
}
