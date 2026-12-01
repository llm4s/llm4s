package org.llm4s.knowledgegraph.neo4j

import org.llm4s.knowledgegraph.{ Edge, Graph, Node }
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import scala.jdk.CollectionConverters._

/**
 * `Neo4jGraphStore.upsertAll` (#2976) plans the whole batch before it opens a transaction: every check a single
 * `upsertNode` / `upsertEdge` makes runs first, so a graph it would refuse sends nothing to the database. The live
 * write is covered by `GraphStoreContract` in `modules/it` (`Neo4jGraphStoreContractSpec`).
 */
class Neo4jBatchPlanSpec extends AnyFunSuite with Matchers {

  private def plan(g: Graph): Neo4jGraphStore.BatchPlan =
    Neo4jGraphStore.batchPlan(g).fold(e => fail(s"expected Right, got Left($e)"), identity)

  private def encoded(props: Map[String, ujson.Value]): java.util.Map[String, AnyRef] =
    Neo4jProperties.encode(props, "test").fold(e => fail(e.message), identity)

  test("an empty graph plans nothing") {
    val p = plan(Graph.empty)
    p.nodeRows shouldBe empty
    p.edgeRows shouldBe empty
    p.externalEndpoints shouldBe empty
  }

  test("a node row carries the id, label and encoded properties") {
    val p = plan(Graph(Map("a" -> Node("a", "Person", Map("n" -> ujson.Num(1)))), Nil))
    p.nodeRows.map(_.asScala.toMap) shouldBe Vector(
      Map("id" -> "a", "label" -> "Person", "props" -> encoded(Map("n" -> ujson.Num(1))))
    )
  }

  test("edges are grouped by relationship type, sorted, one row per (source, target, relationship)") {
    val g = Graph(
      Map("a" -> Node("a", "N"), "b" -> Node("b", "N")),
      List(Edge("a", "b", "R2"), Edge("a", "b", "R1"), Edge("b", "a", "R1"), Edge("b", "b", "R2"))
    )
    val p = plan(g)
    p.edgeRows.map(_._1) shouldBe Vector("R1", "R2")
    p.edgeRows.map { case (t, rows) => t -> rows.map(r => (r.get("src"), r.get("tgt"))) } shouldBe Vector(
      "R1" -> Vector(("a", "b"), ("b", "a")),
      "R2" -> Vector(("a", "b"), ("b", "b"))
    )
  }

  test("a repeated edge is one row, its properties combined as Graph.merge combines them (#2977)") {
    val g = Graph(
      Map("a" -> Node("a", "N"), "b" -> Node("b", "N")),
      List(
        Edge("a", "b", "K", Map("x" -> ujson.Num(1), "y" -> ujson.Num(1))),
        Edge("a", "b", "K", Map("y" -> ujson.Num(2)))
      )
    )
    val rows = plan(g).edgeRows.flatMap(_._2)
    rows should have size 1
    rows.head.get("props") shouldBe encoded(Map("x" -> ujson.Num(1), "y" -> ujson.Num(2)))
  }

  test("the endpoints to check in the database are those not among the graph's nodes, distinct and sorted") {
    val g = Graph(
      Map("a" -> Node("a", "N")),
      List(Edge("a", "z", "R"), Edge("y", "a", "R"), Edge("z", "y", "R"), Edge("a", "a", "R"))
    )
    plan(g).externalEndpoints shouldBe Vector("y", "z")
  }

  test("every check a single upsert makes refuses the whole batch") {
    val nodes = Map("a" -> Node("a", "N"), "b" -> Node("b", "N"))
    val refused = Seq(
      "blank relationship type" -> Graph(nodes, List(Edge("a", "b", "R"), Edge("a", "b", "  "))),
      "backslash in a type"     -> Graph(nodes, List(Edge("a", "b", "A\\u0060B"))),
      "reserved edge property"  -> Graph(nodes, List(Edge("a", "b", "R", Map("llm4s_id" -> ujson.Str("x"))))),
      "reserved node property"  -> Graph(nodes + ("c" -> Node("c", "N", Map("llm4s_label" -> ujson.Str("x")))), Nil)
    )
    refused.foreach { case (what, g) =>
      withClue(what)(Neo4jGraphStore.batchPlan(g) shouldBe a[Left[_, _]])
    }
  }

  test("rows are sent in chunks of at most the chunk size, all of them, in order") {
    val rows = (1 to 2500).toVector
    Neo4jGraphStore.chunks(rows, 1000).map(_.size).toList shouldBe List(1000, 1000, 500)
    Neo4jGraphStore.chunks(rows, 1000).flatten.toVector shouldBe rows
    Neo4jGraphStore.chunks(Vector.empty[Int], 1000).toList shouldBe empty
  }
}
