package org.llm4s.agent.memory.testkit

import org.llm4s.agent.memory._
import org.llm4s.annotation.Experimental
import org.llm4s.error.{ ConfigurationError, NotFoundError, ProcessingError, ValidationError }
import org.llm4s.types.Result

import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

/**
 * The contract every [[org.llm4s.agent.memory.MemoryStore]] must meet (#3038, #3329), as a ScalaTest suite: mix it into
 * a spec, implement [[storeName]], [[semantic]] and [[withStore]], and every case below runs against your store:
 *
 * {{{
 * class MyMemoryStoreContractSpec extends MemoryStoreContract {
 *   protected def storeName: String = "MyMemoryStore"
 *   protected def semantic: Boolean = false
 *   protected def withStore[A](embeddings: EmbeddingService)(body: MemoryStore => A): A = {
 *     val store = MyMemoryStore.open().fold(e => fail(e.message), identity)
 *     MemoryContractCases.after(store.close())(body(store))
 *   }
 * }
 * }}}
 *
 * The cases:
 *
 *  - '''Writes.''' A write over an existing id replaces every field; a batch keeps a repeated id's last occurrence;
 *    `update` changes every field, refuses a changed id, answers a missing one with `NotFoundError`, and drops an
 *    embedding computed for the old content; `replace` stores, then deletes; `delete`, `clear` and `stats`.
 *  - '''Filters.''' Every filter of [[MemoryFilterMatrix]], and 300 random trees of its leaves, in `recall`, `count`,
 *    `search` and `deleteMatching`; a limit applied after the filter; sub-millisecond time bounds; metadata keys
 *    matched exactly.
 *  - '''The keyset cursor.''' Recall order (newest first, then id by its UTF-8 bytes, descending), and
 *    `MemoryFilter.Preceding` paging past memories that share a time, as consolidation pages
 *    (`LLMMemoryManager.consolidatePage`): every memory once, a replacement between pages neither repeating nor
 *    skipping one.
 *  - '''Durability.''' `durable` answers [[expectDurable]]; a durable store gives back everything it held when its
 *    storage is opened again ([[withReopened]]).
 *  - '''Limits and blank queries''', and, for a store that searches by embedding, the shared score rule
 *    (`org.llm4s.vectorstore.SearchScores`, #3037): `(1 + cos) / 2`, a vector that cannot be compared left out, a store
 *    of another dimension a `ConfigurationError`, nothing stored when embedding fails.
 *
 * Eviction under bounds, applied writes and fencing are [[TransactionalMemoryStoreContract]]'s. A store with a known
 * defect lists the case in `knownFailures` with its issue; one that cannot run a case lists it in `unsupported` (see
 * [[MemoryContractCases]]). Timestamps are whole milliseconds, the precision every store keeps.
 */
@Experimental
trait MemoryStoreContract extends MemoryContractCases {

  /** Names the store in the suite's output. */
  protected def storeName: String

  /** True if the store searches by embedding, with the service `withStore` hands it; false for a keyword store. */
  protected def semantic: Boolean

  /** What `durable` must answer for the store under test. */
  protected def expectDurable: Boolean = false

  /** Runs `body` on a fresh, empty store - built with `embeddings`, if it is semantic - then releases it. */
  protected def withStore[A](embeddings: EmbeddingService)(body: MemoryStore => A): A

  /**
   * For a durable store: closes `store`, opens the same storage again - built with `embeddings` - runs `body` on the
   * store it opened, and releases that one. [[withStore]] still releases `store` afterwards, so closing it must be
   * safe twice. It is called only when [[expectDurable]] is true.
   */
  protected def withReopened[A](store: MemoryStore, embeddings: EmbeddingService)(body: MemoryStore => A): A =
    fail(s"$storeName is durable, so its spec must override withReopened")

  import MemoryStoreContract._

  private val t0 = Instant.ofEpochMilli(1_700_000_000_000L)

  private def memory(id: String, content: String, at: Long = 0L): Memory =
    Memory(MemoryId(id), content, MemoryType.Knowledge, timestamp = t0.plusSeconds(at))

  private def run[A](body: (MemoryStore, ContractEmbeddings) => A): A = {
    val embeddings = new ContractEmbeddings
    withStore(embeddings)(store => body(store, embeddings))
  }

  /** Registers a case run on a fresh store and the contract's embedding service. */
  private def storeCase(name: String)(body: (MemoryStore, ContractEmbeddings) => Any): Unit =
    contractCase(name)(run(body))

  private def put(store: MemoryStore, memories: Memory*): MemoryStore = store.storeAll(memories).value

  private def scoresOf(found: Seq[ScoredMemory]): Seq[Double] = found.map(_.score)

  private def ids(memories: Seq[Memory]): Set[String] = memories.map(_.id.value).toSet

  behavior.of(s"A memory store ($storeName)")

  // ===== Writes =====

  storeCase("replace every field, the timestamp included, when an id is stored again") { (s0, _) =>
    val first  = memory("m", "first text", at = 1).withMetadata(Map("k" -> "v")).withImportance(0.2)
    val second = Memory(MemoryId("m"), "second text", MemoryType.Task, Map("k2" -> "v2"), t0.plusSeconds(99), None)
    val s1     = put(put(s0, first), second)
    val got    = s1.get(MemoryId("m")).value.value
    (got.content, got.memoryType, got.metadata, got.timestamp, got.importance) shouldBe
      (("second text", MemoryType.Task, Map("k2" -> "v2"), t0.plusSeconds(99), None))
    s1.count().value shouldBe 1L
  }

  storeCase("store a memory whose id appears twice in a batch as its last occurrence") { (s0, _) =>
    val s1 = put(s0, memory("m", "one"), memory("m", "two"))
    s1.get(MemoryId("m")).value.map(_.content) shouldBe Some("two")
    s1.count().value shouldBe 1L
  }

  storeCase("apply an update to every field, the timestamp included") { (s0, _) =>
    val s1  = put(s0, memory("m", "text", at = 1))
    val s2  = s1.update(MemoryId("m"), _.copy(timestamp = t0.plusSeconds(50)).withImportance(0.7)).value
    val got = s2.get(MemoryId("m")).value.value
    (got.timestamp, got.importance) shouldBe ((t0.plusSeconds(50), Some(0.7)))
  }

  storeCase("refuse an update that changes the id, and change nothing") { (s0, _) =>
    val s1     = put(s0, memory("m", "text"))
    val result = s1.update(MemoryId("m"), _.copy(id = MemoryId("other")))
    result.left.value shouldBe a[ValidationError]
    s1.get(MemoryId("m")).value.map(_.content) shouldBe Some("text")
    s1.get(MemoryId("other")).value shouldBe None
    s1.count().value shouldBe 1L
  }

  storeCase("answer an update of a missing id with NotFoundError") { (s0, _) =>
    s0.update(MemoryId("missing"), identity).left.value shouldBe a[NotFoundError]
  }

  storeCase("not keep an embedding computed for the old content when an update changes the content") {
    (s0, embeddings) =>
      val stale = Array(1f, 0f, 0f)
      val s1    = put(s0, memory("m", "old content").withEmbedding(stale))
      val s2    = s1.update(MemoryId("m"), m => m.copy(content = "new content")).value
      val got   = s2.get(MemoryId("m")).value.value
      got.content shouldBe "new content"
      got.embedding.exists(_.sameElements(stale)) shouldBe false
      if (semantic) got.embedding.map(_.toSeq) shouldBe Some(embeddings.vectorOf("new content").toSeq)
  }

  storeCase("keep an embedding the update supplies with new content") { (s0, _) =>
    val supplied = Array(0f, 1f, 0f)
    val s1       = put(s0, memory("m", "old content").withEmbedding(Array(1f, 0f, 0f)))
    val s2       = s1.update(MemoryId("m"), _.copy(content = "new content").withEmbedding(supplied)).value
    s2.get(MemoryId("m")).value.value.embedding.map(_.toSeq) shouldBe Some(supplied.toSeq)
  }

  storeCase("replace: store what is added, delete what is removed, and skip a removal that is not there") { (s0, _) =>
    val s1 = put(s0, memory("a", "alpha"), memory("b", "beta"))
    val s2 = s1.replace(Seq(memory("c", "gamma")), Seq(MemoryId("a"), MemoryId("absent"))).value
    s2.recall(MemoryFilter.All, 10).value.map(_.id.value).sorted shouldBe Seq("b", "c")
  }

  // Codex on #3289: store, then delete, on every store
  storeCase("replace: delete a memory whose id is both added and removed") { (s0, _) =>
    val s1 = put(s0, memory("a", "alpha"), memory("b", "beta"))
    val s2 = s1.replace(Seq(memory("a", "alpha again"), memory("c", "gamma")), Seq(MemoryId("a"))).value
    s2.recall(MemoryFilter.All, 10).value.map(_.id.value).sorted shouldBe Seq("b", "c")
  }

  storeCase("delete one memory, and treat deleting a missing one as done") { (s0, _) =>
    val s1 = put(s0, memory("a", "alpha"), memory("b", "beta"))
    val s2 = s1.delete(MemoryId("a")).value.delete(MemoryId("absent")).value
    s2.recall(MemoryFilter.All, 10).value.map(_.id.value) shouldBe Seq("b")
    s2.search("alpha", 10, MemoryFilter.All).value.map(_.memory.id.value) should not contain "a"
  }

  storeCase("clear every memory, from the search index too") { (s0, _) =>
    val s1 = put(s0, memory("a", "alpha"), memory("b", "beta")).clear().value
    s1.count().value shouldBe 0L
    s1.search("alpha", 10, MemoryFilter.All).value shouldBe empty
  }

  storeCase("report stats that agree with what recall reads, without reading it (#3040)") { (s0, _) =>
    s0.stats.value shouldBe MemoryStore.statsOf(Seq.empty)
    val s1 = put(
      s0,
      memory("a", "alpha", at = 1).withMetadata(Map("entity_id" -> "e1", "conversation_id" -> "c1")),
      memory("b", "beta", at = 2).copy(memoryType = MemoryType.Task).withMetadata(Map("entity_id" -> "e1")),
      memory("c", "gamma", at = 3).copy(memoryType = MemoryType.Custom("Report")).withEmbedding(Array(1f, 0f, 0f))
    )
    s1.stats.value shouldBe MemoryStore.statsOf(s1.recall(MemoryFilter.All, 10).value)
  }

  storeCase("recall memories of one time by id, descending, and page past them with Preceding (#3040)") { (s0, _) =>
    val s1 = put(
      s0,
      memory("b", "two", at = 5),
      memory("c", "three", at = 5),
      memory("a", "one", at = 5),
      memory("z", "old", at = 1)
    )
    s1.recall(MemoryFilter.All, 10).value.map(_.id.value) shouldBe Seq("c", "b", "a", "z")
    val t    = t0.plusSeconds(5)
    val rest = s1.recall(MemoryFilter.Preceding(t, MemoryId("b")), 10).value.map(_.id.value)
    rest shouldBe Seq("a", "z")
    s1.count(MemoryFilter.Preceding(t, MemoryId("b"))).value shouldBe 2L
  }

  // ===== Limits and blank queries =====

  storeCase("return nothing for a limit or topK below 1, with any filter") { (s0, _) =>
    val s1     = put(s0, memory("a", "alpha"), memory("b", "alpha beta"))
    val custom = MemoryFilter.Custom(_ => true)
    for (n <- Seq(0, -1, Int.MinValue)) {
      s1.recall(MemoryFilter.All, n).value shouldBe empty
      s1.recall(custom, n).value shouldBe empty
      s1.recent(n, MemoryFilter.All).value shouldBe empty
      s1.search("alpha", n, MemoryFilter.All).value shouldBe empty
      s1.search("alpha", n, custom).value shouldBe empty
    }
  }

  storeCase("find nothing for a blank query, without calling the embedding service") { (s0, embeddings) =>
    val s1 = put(s0, memory("a", "alpha"))
    embeddings.calls.set(0)
    for (q <- Seq("", "   ", "\t\n")) s1.search(q, 10, MemoryFilter.All).value shouldBe empty
    embeddings.calls.get shouldBe 0
  }

  // ===== Scores =====

  storeCase("score the better match higher, scores within [0, 1] and non-increasing in result order") {
    (s0, embeddings) =>
      embeddings.define("scala functional programming", Array(1f, 0f, 0f))
      embeddings.define("scala functional programming language", Array(1f, 0f, 0f))
      embeddings.define("scala tooling", Array(1f, 1f, 0f))
      embeddings.define("cooking pasta at home", Array(-1f, 0f, 0f))
      val s1 = put(
        s0,
        memory("strong", "scala functional programming language"),
        memory("weak", "scala tooling"),
        memory("none", "cooking pasta at home")
      )
      val found = s1.search("scala functional programming", 10, MemoryFilter.All).value
      found.map(_.memory.id.value).take(2) shouldBe Seq("strong", "weak")
      found.head.score should be > found(1).score
      scoresOf(found).foreach(score => score should ((be >= 0.0).and(be <= 1.0)))
      scoresOf(found) shouldBe scoresOf(found).sorted(Ordering[Double].reverse)
  }

  // ===== Filters at the edges =====

  storeCase("honour a sub-millisecond time bound exactly") { (s0, _) =>
    val at = t0.plusSeconds(10)
    val s1 = put(s0, memory("m", "text", at = 10))
    def ids(after: Option[Instant], before: Option[Instant]) =
      s1.recall(MemoryFilter.ByTimeRange(after, before), 10).value.map(_.id.value)
    ids(Some(at.plusNanos(500_000)), None) shouldBe empty
    ids(Some(at.minusNanos(500_000)), None) shouldBe Seq("m")
    ids(None, Some(at.plusNanos(500_000))) shouldBe Seq("m")
    ids(None, Some(at.minusNanos(500_000))) shouldBe empty
    s1.count(MemoryFilter.ByTimeRange(Some(at.plusNanos(1)), None)).value shouldBe 0L
  }

  storeCase("match a metadata key exactly, never a key that ends in it after a quote") { (s0, _) =>
    val s1 = put(s0, memory("m", "text").withMetadata(Map("say \"a" -> "plain")))
    s1.recall(MemoryFilter.ByMetadata("a", "plain"), 10).value shouldBe empty
    s1.recall(MemoryFilter.HasMetadata("a"), 10).value shouldBe empty
    s1.count(MemoryFilter.ByMetadata("say \"a", "plain")).value shouldBe 1L
  }

  // ===== The vector score rule (semantic stores) =====

  storeCase("score (1 + cos) / 2: identical 1.0, orthogonal 0.5, opposite 0.0") { (s0, embeddings) =>
    assume(semantic, "a keyword store has no vector scores")
    embeddings.define("query", Array(1f, 0f))
    val s1 = put(
      s0,
      memory("same", "same").withEmbedding(Array(2f, 0f)),
      memory("orthogonal", "orthogonal").withEmbedding(Array(0f, 3f)),
      memory("opposite", "opposite").withEmbedding(Array(-1f, 0f))
    )
    val found = s1.search("query", 10, MemoryFilter.All).value.map(sm => sm.memory.id.value -> sm.score).toMap
    found("same") shouldBe 1.0 +- 1e-6
    found("orthogonal") shouldBe 0.5 +- 1e-6
    found("opposite") shouldBe 0.0 +- 1e-6
  }

  storeCase("leave out a memory whose embedding is all zeros, and answer a zero query without failing") {
    (s0, embeddings) =>
      assume(semantic, "a keyword store compares no vectors")
      embeddings.define("query", Array(1f, 0f))
      embeddings.define("zero query", Array(0f, 0f))
      val s1 = put(
        s0,
        memory("zero", "zero vector").withEmbedding(Array(0f, 0f)),
        memory("real", "real vector").withEmbedding(Array(1f, 1f))
      )
      s1.search("query", 10, MemoryFilter.All).value.map(_.memory.id.value) shouldBe Seq("real")
      val zero = s1.search("zero query", 10, MemoryFilter.All).value
      scoresOf(zero).foreach(score => score should ((be >= 0.0).and(be <= 1.0)))
  }

  storeCase("rank only the memories of the query's dimension, and refuse a store of none") { (s0, embeddings) =>
    assume(semantic, "a keyword store compares no vectors")
    embeddings.define("query", Array(1f, 0f, 0f))
    val s1 = put(
      s0,
      memory("three", "three dimensions").withEmbedding(Array(1f, 0f, 0f)),
      memory("four", "four dimensions").withEmbedding(Array(1f, 0f, 0f, 0f))
    )
    s1.search("query", 10, MemoryFilter.All).value.map(_.memory.id.value) shouldBe Seq("three")
    val s2 = s1.delete(MemoryId("three")).value
    s2.search("query", 10, MemoryFilter.All).left.value shouldBe a[ConfigurationError]
  }

  storeCase("store nothing when embedding fails") { (s0, embeddings) =>
    assume(semantic, "a keyword store embeds nothing")
    embeddings.failOn("refused text")
    val s1 = put(s0, memory("kept", "kept text"))
    s1.storeAll(Seq(memory("new", "fine text"), memory("bad", "refused text"))).isLeft shouldBe true
    s1.replace(Seq(memory("bad", "refused text")), Seq(MemoryId("kept"))).isLeft shouldBe true
    s1.recall(MemoryFilter.All, 10).value.map(_.id.value) shouldBe Seq("kept")
  }

  // ===== Filters: the matrix =====

  import MemoryFilterMatrix.{ filters, fixtures }

  /** `store` holding exactly the matrix's fixtures. */
  private def loaded(store: MemoryStore): MemoryStore = store.clear().value.storeAll(fixtures).value

  storeCase("recall and count exactly the memories each filter of the matrix matches") { (s0, _) =>
    val s1 = loaded(s0)
    for ((name, filter) <- filters) withClue(s"$name: ") {
      val expected = fixtures.filter(filter.matches)
      ids(s1.recall(filter, 100).value) shouldBe ids(expected)
      s1.count(filter).value shouldBe expected.size.toLong
    }
  }

  storeCase("return from search only memories each filter of the matrix matches") { (s0, _) =>
    val s1 = loaded(s0)
    for ((name, filter) <- filters) withClue(s"$name: ") {
      val found = s1.search("note plan identifiers case", 100, filter).value.map(_.memory)
      found.foreach(m => withClue(s"${m.id.value}: ")(filter.matches(m) shouldBe true))
      // a store that searches by embedding ranks every embedded memory the filter accepts
      if (semantic) ids(found) shouldBe ids(fixtures.filter(filter.matches))
    }
  }

  storeCase("keep only the memories each filter of the matrix does not match after deleteMatching") { (s0, _) =>
    for ((name, filter) <- filters) withClue(s"$name: ") {
      val after = loaded(s0).deleteMatching(filter).value
      ids(after.recall(MemoryFilter.All, 100).value) shouldBe ids(fixtures.filterNot(filter.matches))
    }
  }

  /** Leaves for the random trees: SQL-expressible, awkward (case folding, NULLs, JSON-path keys) and `Custom`. */
  private lazy val leaves: Vector[MemoryFilter] = filters.map(_._2).filter(MemoryFilterMatrix.isLeaf).toVector

  storeCase("answer recall and count like `matches` for 300 random filter trees") { (s0, _) =>
    val s1     = loaded(s0)
    val random = new scala.util.Random(20261006L)
    (1 to 300).foreach { n =>
      val tree     = MemoryFilterMatrix.randomTree(leaves, random, 3)
      val expected = ids(fixtures.filter(tree.matches))
      withClue(s"tree #$n $tree: ") {
        ids(s1.recall(tree, 1000).value) shouldBe expected
        s1.count(tree).value shouldBe expected.size.toLong
      }
    }
  }

  storeCase("delete exactly the memories `matches` accepts for 40 random filter trees") { (s0, _) =>
    val random = new scala.util.Random(20261007L)
    (1 to 40).foreach { n =>
      val tree  = MemoryFilterMatrix.randomTree(leaves, random, 3)
      val after = loaded(s0).deleteMatching(tree).value
      withClue(s"tree #$n $tree: ") {
        ids(after.recall(MemoryFilter.All, 1000).value) shouldBe ids(fixtures.filterNot(tree.matches))
      }
    }
  }

  storeCase("apply a limit after the filter: the most recent matching memories, never fewer") { (s0, _) =>
    val s1       = loaded(s0)
    val filter   = MemoryFilter.Custom(m => m.id.value.startsWith("pct") || m.id.value.startsWith("snake"))
    val expected = fixtures.filter(filter.matches).sortBy(m => -m.timestamp.toEpochMilli).take(2)
    s1.recall(filter, 2).value.map(_.id.value) shouldBe expected.map(_.id.value)
    // The two most recent memories overall match nothing here: a limit applied first would leave nothing
    s1.recall(MemoryFilter.Custom(_.id.value.startsWith("pct")), 1).value.map(_.id.value) shouldBe Seq("pct-1000")
  }

  // ===== The keyset cursor, as consolidation pages =====

  /** 23 memories in five groups that share a time, ids not in time order, some beyond the BMP. */
  private def pagingFixture: Seq[Memory] =
    for {
      (at, n) <- Seq(50L -> 6, 40L -> 1, 30L -> 7, 20L -> 5, 10L -> 4)
      i       <- 1 to n
    } yield {
      val tag = if (i % 3 == 2) "😀" else if (i % 3 == 0) "～" else ""
      memory(s"g$at-${('a' + (i * 5) % n).toChar}$tag$i", s"memory $at $i", at)
    }

  /** The pages `recall` gives from the newest to the oldest, `size` at a time, as `consolidatePage` walks them. */
  private def pages(
    store: MemoryStore,
    olderThan: Instant,
    size: Int,
    between: (MemoryStore, Seq[Memory]) => MemoryStore = (s, _) => s
  ): Vector[Seq[Memory]] = {
    @scala.annotation.tailrec
    def walk(s: MemoryStore, cursor: Option[Memory], acc: Vector[Seq[Memory]]): Vector[Seq[Memory]] = {
      val window = cursor.fold(MemoryFilter.before(olderThan))(c =>
        MemoryFilter.And(MemoryFilter.before(olderThan), MemoryFilter.Preceding(c.timestamp, c.id))
      )
      val page = s.recall(window, size).value
      if (page.size < size) acc :+ page
      else walk(between(s, page), page.lastOption, acc :+ page)
    }
    walk(store, None, Vector.empty)
  }

  storeCase("page with before and Preceding as consolidation does: every old memory once, in recall order") { (s0, _) =>
    val all       = pagingFixture
    val s1        = put(s0, all*)
    val olderThan = t0.plusSeconds(45)
    val expected  = s1.recall(MemoryFilter.before(olderThan), 1000).value
    expected.map(_.id.value).toSet shouldBe all.filterNot(_.timestamp.isAfter(olderThan)).map(_.id.value).toSet
    expected shouldBe expected.sorted(MemoryFilter.RecallOrder)
    for (size <- Seq(1, 3, 4, 7, 100)) withClue(s"pages of $size: ") {
      pages(s1, olderThan, size).flatten.map(_.id.value) shouldBe expected.map(_.id.value)
    }
  }

  storeCase("keep the cursor's place when a replacement between pages removes what it paged") { (s0, _) =>
    val all       = pagingFixture
    val s1        = put(s0, all*)
    val olderThan = t0.plusSeconds(45)
    val expected  = s1.recall(MemoryFilter.before(olderThan), 1000).value
    val summaries = new AtomicInteger()
    // each page is replaced by one summary, newer than `olderThan`, as a consolidation's summary is
    val walked = pages(
      s1,
      olderThan,
      4,
      (s, page) =>
        s.replace(Seq(memory(s"summary-${summaries.incrementAndGet()}", "summary", at = 100)), page.map(_.id)).value
    ).flatten
    walked.map(_.id.value) shouldBe expected.map(_.id.value)
  }

  // ===== Durability =====

  storeCase("say whether what it holds outlives it")((s0, _) => s0.durable shouldBe expectDurable)

  storeCase("give back everything it holds when its storage is opened again") { (s0, embeddings) =>
    assume(expectDurable, "a store that is not durable keeps nothing past its close")
    val held = Seq(
      memory("a", "alpha", at = 1).withMetadata(Map("entity_id" -> "e1", "say \"q\"" -> "\\ 50%_")),
      memory("b", "beta", at = 2).copy(memoryType = MemoryType.Custom("Report")).withImportance(0.25),
      memory("c", "gamma", at = 3).withEmbedding(Array(0f, 1f, 0f))
    )
    val s1     = put(s0, held*)
    val before = s1.recall(MemoryFilter.All, 10).value
    val stats  = s1.stats.value
    withReopened(s1, embeddings) { again =>
      again.durable shouldBe true
      val after = again.recall(MemoryFilter.All, 10).value
      after.map(m => (m.id, m.content, m.memoryType, m.metadata, m.timestamp, m.importance)) shouldBe
        before.map(m => (m.id, m.content, m.memoryType, m.metadata, m.timestamp, m.importance))
      after.map(_.embedding.map(_.toSeq)) shouldBe before.map(_.embedding.map(_.toSeq))
      again.stats.value shouldBe stats
    }
  }

  registerConsistencyCheck("MemoryStoreContract")
}

@Experimental
object MemoryStoreContract {

  /**
   * An embedding service for the contract: a text it was given a vector for embeds as that vector, any other as a
   * deterministic 3-dimensional one; a text it was told to refuse fails. It counts its calls.
   */
  final class ContractEmbeddings extends EmbeddingService {
    private val vectors = scala.collection.concurrent.TrieMap.empty[String, Array[Float]]
    private val refused = scala.collection.concurrent.TrieMap.empty[String, Unit]
    val calls           = new AtomicInteger()

    def define(text: String, vector: Array[Float]): Unit = vectors.put(text, vector): Unit
    def failOn(text: String): Unit                       = refused.put(text, ()): Unit

    def vectorOf(text: String): Array[Float] =
      vectors.getOrElse(
        text, {
          val h = text.hashCode
          Array(1f + (h & 0xff) / 256f, ((h >> 8) & 0xff) / 256f, ((h >> 16) & 0xff) / 256f)
        }
      )

    override def embed(text: String): Result[Array[Float]] = {
      calls.incrementAndGet()
      if (refused.contains(text)) Left(ProcessingError("contract-embeddings", s"refused: $text"))
      else Right(vectorOf(text))
    }

    override def embedBatch(texts: Seq[String]): Result[Seq[Array[Float]]] =
      texts.foldLeft[Result[Vector[Array[Float]]]](Right(Vector.empty))((acc, t) =>
        acc.flatMap(v => embed(t).map(v :+ _))
      )

    override def dimensions: Int = 3
  }
}
