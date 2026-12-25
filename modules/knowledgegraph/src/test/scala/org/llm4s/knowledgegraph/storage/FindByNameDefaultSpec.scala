package org.llm4s.knowledgegraph.storage

import org.llm4s.error.ProcessingError
import org.llm4s.knowledgegraph.{ Graph, Node }
import org.llm4s.types.Result
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

/** How the default of [[GraphStore.findByName]] reads a store (#2985); [[GraphStoreContract]] has what it finds. */
class FindByNameDefaultSpec extends AnyFunSuite with Matchers {

  /** Records the cursor of every page read; reading the page after `failAfter` fails. */
  private class Paged(store: InMemoryGraphStore, failAfter: Option[String] = None) extends OnlyAbstractMethods(store) {
    var cursors: Vector[Option[String]] = Vector.empty

    override def loadPage(limit: Int, after: Option[String]): Result[GraphPage] = {
      cursors = cursors :+ after
      if (after.isDefined && after == failAfter) Left(ProcessingError("test", "the store is gone"))
      else store.loadPage(limit, after)
    }
  }

  private def storeOf(nodes: Int): InMemoryGraphStore = new InMemoryGraphStore(
    Graph((1 to nodes).map(i => f"n$i%04d").map(id => id -> Node(id, "N", Map("name" -> ujson.Str("Acme")))).toMap, Nil)
  )

  test("several names are one read of the graph, a page at a time") {
    val store = new Paged(storeOf(2100))
    store.findByName(NameLookup(Seq("acme", "globex", "corp"), limit = 1)).map(_.map(_.map(_.id))) shouldBe
      Right(Seq(Seq("n0001"), Seq.empty, Seq.empty))
    store.cursors shouldBe Vector(None, Some("n1000"), Some("n2000"))
  }

  test("names without words, or a limit below 1, read nothing") {
    val store = new Paged(storeOf(1))
    store.findByName(NameLookup(Seq("???", ""))) shouldBe Right(Seq(Seq.empty, Seq.empty))
    store.findByName(NameLookup(Seq.empty)) shouldBe Right(Seq.empty)
    store.findByName(NameLookup(Seq("acme")).withLimit(0)).isLeft shouldBe true
    store.cursors shouldBe empty
  }

  test("a page that cannot be read is the lookup's error, not a shorter result") {
    val store = new Paged(storeOf(1100), failAfter = Some("n1000"))
    store.findByName(NameLookup(Seq("acme"))).left.map(_.message).left.toOption.get should include("the store is gone")
  }
}
