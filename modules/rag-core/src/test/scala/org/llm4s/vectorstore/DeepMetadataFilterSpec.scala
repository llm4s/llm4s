package org.llm4s.vectorstore

import org.llm4s.vectorstore.MetadataFilter._
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * A long chain of `And` or `Or` is read by every store (#4682): `filters.reduce(Or(_, _))` over a user's 10,000
 * groups is 10,000 deep, and each store rendered it by recursion, one frame per level, until the stack overflowed.
 */
class DeepMetadataFilterSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val Many = 10000

  // what SQLite runs: 3,000 conditions overflowed a 1 MB stack, and fit SQLite's 1 MB limit on a statement's length
  private val SqliteMany = 3000

  private def chain(n: Int, join: (MetadataFilter, MetadataFilter) => MetadataFilter): MetadataFilter =
    (0 until n).map(i => Equals("docId", s"d$i"): MetadataFilter).reduce(join)

  /** `body` on a thread with a 1 MB stack, as a server's worker may have; its error, if it throws, as a value. */
  private def onSmallStack[A](body: => A): Either[Throwable, A] = {
    @volatile var out: Either[Throwable, A] = Left(new IllegalStateException("did not run"))
    val worker = new Thread(
      null,
      () =>
        out =
          try Right(body)
          catch { case e: Throwable => Left(e) },
      "deep-filter",
      1L << 20
    )
    worker.start()
    worker.join()
    out
  }

  /** How deep `filter` is, without recursion, so a test of a filter that was not balanced fails rather than overflows. */
  private def depthOf(filter: MetadataFilter): Int = {
    var deepest = 0
    var pending = List(filter -> 1)
    while (pending.nonEmpty) {
      val (next, at) = pending.head
      pending = pending.tail
      deepest = math.max(deepest, at)
      next match {
        case And(l, r) => pending = (l -> (at + 1)) :: (r -> (at + 1)) :: pending
        case Or(l, r)  => pending = (l -> (at + 1)) :: (r -> (at + 1)) :: pending
        case Not(f)    => pending = (f -> (at + 1)) :: pending
        case _         =>
      }
    }
    deepest
  }

  "MetadataFilter.balanced" should "return a filter no deeper than BalancedDepth as it is" in {
    val small = And(Equals("a", "1"), Or(Equals("b", "2"), Not(HasKey("c"))))
    MetadataFilter.balanced(small) shouldBe theSameInstanceAs(small)
    val edge = chain(MetadataFilter.BalancedDepth, And(_, _))
    MetadataFilter.balanced(edge) shouldBe theSameInstanceAs(edge)
  }

  it should "rebuild a long chain as a balanced tree of the same conditions, in order" in {
    for (join <- Seq[(MetadataFilter, MetadataFilter) => MetadataFilter](And(_, _), Or(_, _))) {
      val deep     = onSmallStack(chain(Many, join)).value
      val balanced = onSmallStack(MetadataFilter.balanced(deep)).value
      depthOf(balanced) should be <= 15
      MetadataFilter.leaves(balanced) shouldBe MetadataFilter.leaves(deep)
      MetadataFilter.leaves(balanced).size shouldBe Many
    }
    // a right-leaning chain, and operators mixed inside a chain
    val right = (0 until Many).map(i => Equals("k", s"$i"): MetadataFilter).reduceRight(And(_, _))
    depthOf(MetadataFilter.balanced(right)) should be <= 15
    val mixed = chain(Many, (l, r) => And(l, Or(r, Not(HasKey("x")))))
    val b     = onSmallStack(MetadataFilter.balanced(mixed)).value
    depthOf(b) should be <= 20
    MetadataFilter.leaves(b) shouldBe MetadataFilter.leaves(mixed)
  }

  it should "drop a Not of a Not, keeping one of an odd run" in {
    def nots(n: Int): MetadataFilter = (0 until n).foldLeft(Equals("a", "1"): MetadataFilter)((f, _) => Not(f))
    // compared with ==, as a failure's message would print, by recursion, the 10,000 Nots of a filter not balanced
    (MetadataFilter.balanced(nots(Many)) == Equals("a", "1")) shouldBe true
    (MetadataFilter.balanced(nots(Many + 1)) == Not(Equals("a", "1"))) shouldBe true
  }

  "MetadataFilter.leaves" should "read a filter of any depth, left to right" in {
    val deep = chain(Many, And(_, _))
    onSmallStack(MetadataFilter.leaves(deep)).value.map {
      case Equals(_, v) => v; case other => fail(s"$other")
    } shouldBe
      (0 until Many).map(i => s"d$i")
    MetadataFilter.leaves(Not(Or(HasKey("a"), All))) shouldBe Vector(HasKey("a"), All)
  }

  "A store's filter checks" should "read a long chain: refuseComparisons and MetadataSchema" in {
    val withRange = And(chain(Many, And(_, _)), Gt("year", 2020))
    onSmallStack(MetadataFilter.refuseComparisons("x", Some(withRange))).value shouldBe defined
    onSmallStack(MetadataFilter.refuseComparisons("x", Some(chain(Many, Or(_, _))))).value shouldBe None
    val schema = MetadataSchema(MetadataField.text("docId"))
    onSmallStack(schema.validate(chain(Many, Or(_, _)))).value.isRight shouldBe true
    onSmallStack(schema.validate(And(chain(Many, Or(_, _)), Equals("other", "x")))).value.isLeft shouldBe true
  }

  "The Postgres filter SQL" should "render a long chain, a key and a value for each condition" in {
    val (sql, params) = onSmallStack(PgMetadataFilterSql(chain(Many, Or(_, _)))).value
    params should have size 2L * Many
    params.takeRight(2) shouldBe Seq("docId", s"d${Many - 1}")
    sql.count(_ == '(') should be > Many
  }

  it should "render a short filter as it always did" in {
    PgMetadataFilterSql(And(And(Equals("a", "1"), Equals("b", "2")), Equals("c", "3")))._1 should startWith("((")
  }

  "The SQLite vector store" should "search, count, list and delete by a long chain, matching what it names" in {
    val store = SQLiteVectorStore.inMemory().value
    try {
      (0 until 20).foreach(i =>
        store.upsert(VectorRecord(s"r$i", Array(1f, 0f), Some(s"text $i"), Map("docId" -> s"d$i"))).value
      )
      // 3,000 ids of which 10 are stored, or-ed, and and-ed with a condition every record meets
      val ids    = (0 until 10) ++ (1000 until 1000 + SqliteMany - 10)
      val named  = ids.map(i => Equals("docId", s"d$i"): MetadataFilter).reduce(Or(_, _))
      val wanted = And(named, HasKey("docId"))
      onSmallStack(store.count(Some(wanted))).value.value shouldBe 10L
      onSmallStack(store.search(Array(1f, 0f), 50, Some(wanted))).value.value.map(_.record.id).toSet shouldBe
        (0 until 10).map(i => s"r$i").toSet
      onSmallStack(store.list(50, 0, Some(wanted))).value.value should have size 10
      onSmallStack(store.deleteByFilter(wanted)).value.value shouldBe 10L
      store.count(None).value shouldBe 10L
      // a statement longer than SQLite takes is its error, a Left, never an overflow
      onSmallStack(store.count(Some(chain(Many, Or(_, _))))).value.left.value.message should include("too long")
    } finally store.close()
  }

  "The SQLite keyword index" should "search by a long chain" in {
    val index = SQLiteKeywordIndex.inMemory().value
    try {
      (0 until 20).foreach(i => index.index(KeywordDocument(s"r$i", s"refund rules $i", Map("docId" -> s"d$i"))).value)
      onSmallStack(index.search("refund", 50, Some(chain(SqliteMany, Or(_, _))))).value.value.map(_.id).toSet shouldBe
        (0 until 20).map(i => s"r$i").toSet
      onSmallStack(index.search("refund", 50, Some(chain(Many, Or(_, _))))).value.isLeft shouldBe true
    } finally index.close()
  }
}
