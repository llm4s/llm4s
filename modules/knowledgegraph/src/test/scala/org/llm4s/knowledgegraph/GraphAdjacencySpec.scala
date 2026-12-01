package org.llm4s.knowledgegraph

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import java.io.{ ByteArrayInputStream, ByteArrayOutputStream, ObjectInputStream, ObjectOutputStream }
import scala.util.Random

/**
 * `Graph`'s adjacency lookups answer from an index rather than a scan of every edge (#2976), and nothing else about
 * `Graph` changes. Written against the code before the index: the expected values are the full scans the methods were
 * defined as (`edges.filter(...)`), and the case-class checks pin what an index must not disturb.
 */
class GraphAdjacencySpec extends AnyFunSuite with Matchers {

  private def graph(seed: Long, nodeCount: Int, edgeCount: Int): Graph = {
    val rnd   = new Random(seed)
    val ids   = (0 until nodeCount).map(i => s"n$i")
    val nodes = ids.map(id => id -> Node(id, "N")).toMap
    // Endpoints outside the node map, self-loops and repeated keys too: the constructor does not check
    def endpoint(): String = if (rnd.nextInt(10) == 0) s"ghost${rnd.nextInt(3)}" else ids(rnd.nextInt(nodeCount))
    val edges = List.fill(edgeCount) {
      val s = endpoint()
      val t = if (rnd.nextInt(8) == 0) s else endpoint()
      Edge(s, t, Seq("A", "B", "C")(rnd.nextInt(3)), Map("i" -> ujson.Num(rnd.nextInt(5).toDouble)))
    }
    Graph(nodes, edges)
  }

  private def idsOf(g: Graph): Seq[String] =
    (g.nodes.keys ++ g.edges.flatMap(e => Seq(e.source, e.target)) ++ Seq("missing", "")).toSeq.distinct.sorted

  test("getOutgoingEdges, getIncomingEdges and getConnectedEdges return what a scan of the edges returns, in order") {
    (1L to 20L).foreach { seed =>
      val g = graph(seed, nodeCount = 15, edgeCount = 60)
      idsOf(g).foreach { id =>
        withClue(s"seed $seed, node '$id': ") {
          g.getOutgoingEdges(id) shouldBe g.edges.filter(_.source == id)
          g.getIncomingEdges(id) shouldBe g.edges.filter(_.target == id)
          g.getConnectedEdges(id) shouldBe g.edges.filter(e => e.source == id || e.target == id)
        }
      }
    }
  }

  test("getNeighbors and hasEdge answer as the scan of the edges does") {
    (1L to 20L).foreach { seed =>
      val g   = graph(seed, nodeCount = 12, edgeCount = 50)
      val ids = idsOf(g)
      ids.foreach { id =>
        val expected = g.edges
          .flatMap(e => if (e.source == id) Some(e.target) else if (e.target == id) Some(e.source) else None)
          .toSet
          .flatMap(g.nodes.get)
        withClue(s"seed $seed, node '$id': ")(g.getNeighbors(id) shouldBe expected)
      }
      for {
        s   <- ids
        t   <- ids
        rel <- Seq(None, Some("A"), Some("B"), Some("C"), Some("a"))
      } withClue(s"seed $seed, $s -> $t, $rel: ") {
        g.hasEdge(s, t, rel) shouldBe g.edges.exists(e =>
          e.source == s && e.target == t && rel.forall(_ == e.relationship)
        )
      }
    }
  }

  test("a graph built by addEdge, merge and copy answers from its own edges, not an earlier graph's") {
    val g0 = Graph.empty.addNode(Node("a", "N")).addNode(Node("b", "N")).addEdge(Edge("a", "b", "R"))
    g0.getOutgoingEdges("a") shouldBe List(Edge("a", "b", "R"))
    val g1 = g0.addEdge(Edge("b", "a", "R"))
    g1.getOutgoingEdges("b") shouldBe List(Edge("b", "a", "R"))
    g0.getOutgoingEdges("b") shouldBe Nil
    val g2 = g1.copy(edges = Nil)
    g2.getConnectedEdges("a") shouldBe Nil
    g1.getConnectedEdges("a") shouldBe List(Edge("a", "b", "R"), Edge("b", "a", "R"))
    val g3 = g2.merge(Graph(Map.empty, List(Edge("a", "a", "SELF"))))
    g3.getConnectedEdges("a") shouldBe List(Edge("a", "a", "SELF"))
    g3.getIncomingEdges("a") shouldBe List(Edge("a", "a", "SELF"))
  }

  // ─── What the index must not change: Graph is still the case class of its nodes and edges ────────────────────────

  private val sample = Graph(
    Map("a" -> Node("a", "Person"), "b" -> Node("b", "Org")),
    List(Edge("a", "b", "WORKS_AT"), Edge("b", "b", "SELF"))
  )

  test("equality and hashCode depend on nodes and edges only, before and after a lookup") {
    val twin = Graph(sample.nodes, sample.edges)
    sample.getConnectedEdges("b") should have size 2
    sample shouldBe twin
    sample.hashCode shouldBe twin.hashCode
    twin.getOutgoingEdges("a") should have size 1
    sample shouldBe twin
    sample should not be sample.copy(edges = sample.edges.reverse)
  }

  test("Graph has the same two fields, copy and pattern match") {
    sample.productArity shouldBe 2
    sample.productElementNames.toList shouldBe List("nodes", "edges")
    val Graph(nodes, edges) = sample: @unchecked
    nodes shouldBe sample.nodes
    edges shouldBe sample.edges
    sample.copy(nodes = Map.empty).nodes shouldBe empty
    sample.toString shouldBe s"Graph(${sample.nodes},${sample.edges})"
  }

  test("Java serialisation round-trips a Graph whose adjacency has been used, and the copy answers lookups") {
    sample.getOutgoingEdges("a") should have size 1
    val bytes = new ByteArrayOutputStream()
    val out   = new ObjectOutputStream(bytes)
    out.writeObject(sample)
    out.close()
    val back = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray)).readObject().asInstanceOf[Graph]
    back shouldBe sample
    back.getOutgoingEdges("a") shouldBe List(Edge("a", "b", "WORKS_AT"))
    back.getConnectedEdges("b") shouldBe sample.edges
  }
}
