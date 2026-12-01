package org.llm4s.knowledgegraph.storage

import org.llm4s.knowledgegraph.{ Edge, Graph, Node }
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

/** The adjacency indexes of `Graph` and `InMemoryGraphStore` (#2976) answer as the edge-list scans they replace. */
class AdjacencyIndexSpec extends AnyFunSuite with Matchers {

  private def ok[A](r: org.llm4s.types.Result[A]): A = r.fold(e => fail(s"expected Right, got Left($e)"), identity)

  private val nodes = Seq("a", "b", "c").map(id => id -> Node(id, "N")).toMap
  private val edges = List(
    Edge("a", "b", "R1"),
    Edge("b", "a", "R2"),
    Edge("a", "a", "SELF"),
    Edge("c", "a", "R3"),
    Edge("a", "c", "R4")
  )
  private val graph = Graph(nodes, edges)

  test("Graph: outgoing, incoming and connected edges come in edge-list order, a self-loop once") {
    graph.getOutgoingEdges("a") shouldBe edges.filter(_.source == "a")
    graph.getIncomingEdges("a") shouldBe edges.filter(_.target == "a")
    graph.getConnectedEdges("a") shouldBe edges.filter(e => e.source == "a" || e.target == "a")
    graph.getConnectedEdges("a").count(_.relationship == "SELF") shouldBe 1
    graph.getOutgoingEdges("missing") shouldBe Nil
    graph.getNeighbors("a").map(_.id) shouldBe Set("a", "b", "c")
  }

  test("Graph: hasEdge reads the index, with and without a relationship") {
    graph.hasEdge("a", "b") shouldBe true
    graph.hasEdge("a", "b", Some("R1")) shouldBe true
    graph.hasEdge("a", "b", Some("R2")) shouldBe false
    graph.hasEdge("b", "c") shouldBe false
  }

  test("Graph: a graph built from another by addEdge or merge has its own index") {
    val more = graph.addEdge(Edge("b", "c", "R5"))
    graph.getOutgoingEdges("b") shouldBe List(Edge("b", "a", "R2"))
    more.getOutgoingEdges("b") shouldBe List(Edge("b", "a", "R2"), Edge("b", "c", "R5"))
    graph.merge(more).getIncomingEdges("c").map(_.relationship) shouldBe List("R4", "R5")
  }

  test("InMemoryGraphStore: neighbours in write order, and a re-upserted edge moves to the end") {
    val store = ok(InMemoryGraphStore.fromGraph(graph))
    ok(store.getNeighbors("a", Direction.Both)).map(_.edge) shouldBe graph.getConnectedEdges("a")
    ok(store.upsertEdge(Edge("a", "b", "R1", Map("w" -> ujson.Num(1)))))
    ok(store.getNeighbors("a", Direction.Outgoing)).map(_.edge.relationship) shouldBe List("SELF", "R4", "R1")
    ok(store.loadAll()).edges.last shouldBe Edge("a", "b", "R1", Map("w" -> ujson.Num(1)))
  }

  test("InMemoryGraphStore: deleting a node removes its edges, an edge to a missing node included") {
    val store = new InMemoryGraphStore(Graph(nodes, Edge("ghost", "b", "DANGLING") :: edges))
    ok(store.deleteNode("a"))
    ok(store.loadAll()).edges shouldBe List(Edge("ghost", "b", "DANGLING"))
    ok(store.deleteNode("ghost"))
    ok(store.loadAll()) shouldBe Graph(nodes - "a", Nil)
    ok(store.getNeighbors("b")) shouldBe Nil
  }

  test("InMemoryGraphStore: a cursor that is not a node id starts the page at the next id") {
    val store = ok(InMemoryGraphStore.fromGraph(graph))
    val page  = ok(store.loadPage(1, Some("aa")))
    page.graph.nodes.keySet shouldBe Set("b")
    page.graph.edges shouldBe List(Edge("b", "a", "R2"))
    page.next shouldBe Some("b")
  }

  test("InMemoryGraphStore: a failed upsertAll leaves the store unchanged") {
    val store  = ok(InMemoryGraphStore.fromGraph(graph))
    val before = ok(store.loadAll())
    store.upsertAll(Graph(Map("d" -> Node("d", "N")), List(Edge("d", "nowhere", "R")))) shouldBe a[Left[_, _]]
    (ok(store.loadAll()) should be).theSameInstanceAs(before)
  }

  test("Default upsertAll: no write once a check fails, and nodes before edges (#2963)") {
    val inner = new InMemoryGraphStore()
    val store = new OnlyAbstractMethods(inner)
    store.upsertAll(Graph(Map("x" -> Node("x", "N")), List(Edge("x", "y", "R")))) shouldBe a[Left[_, _]]
    ok(inner.loadAll()) shouldBe Graph.empty
    ok(store.upsertAll(Graph(Map("x" -> Node("x", "N"), "y" -> Node("y", "N")), List(Edge("x", "y", "R")))))
    ok(inner.loadAll()).edges shouldBe List(Edge("x", "y", "R"))
  }
}
