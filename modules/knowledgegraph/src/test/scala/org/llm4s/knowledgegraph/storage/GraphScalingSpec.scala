package org.llm4s.knowledgegraph.storage

import org.llm4s.knowledgegraph.{ Edge, Graph, Node }
import org.llm4s.testutil.{ LinearTime, PerformanceTest }
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

/**
 * Adjacency lookups, edge writes, degree statistics and batch writes cost time linear in the graph (#2976). Before
 * the change `Graph.getOutgoingEdges` / `getIncomingEdges` / `getConnectedEdges` scanned every edge, so a lookup per
 * node was O(V x E); in-memory `upsertEdge` filtered and appended to a `List`, O(E) per write; and a JSON store wrote
 * the whole file once per element of a batch.
 *
 * Scaling, not absolute time, through [[LinearTime]]: 4n costs at most 8 times n. Each operation builds its store or
 * graph from scratch, so an index built on first use is paid for inside the measurement.
 */
class GraphScalingSpec extends AnyFunSuite with Matchers {

  /** `n` nodes, each with two outgoing edges and a self-loop on every tenth node. */
  private def graph(n: Int): Graph = {
    val nodes = (0 until n).map(i => s"n$i" -> Node(s"n$i", "N")).toMap
    val edges = (0 until n).toList.flatMap { i =>
      val e = List(Edge(s"n$i", s"n${(i + 1) % n}", "NEXT"), Edge(s"n$i", s"n${(i * 7 + 3) % n}", "JUMP"))
      if (i % 10 == 0) Edge(s"n$i", s"n$i", "SELF") :: e else e
    }
    Graph(nodes, edges)
  }

  private val n = 4000

  private def everyLookup(g: Graph): Int =
    g.nodes.keys.iterator.map { id =>
      g.getOutgoingEdges(id).size + g.getIncomingEdges(id).size + g.getConnectedEdges(id).size +
        g.getNeighbors(id).size
    }.sum

  test("Graph: the outgoing, incoming and connected edges of every node in time linear in the graph", PerformanceTest) {
    LinearTime.assertLinear("Graph adjacency of every node", graph(n), graph(4 * n)) { g =>
      everyLookup(Graph(g.nodes, g.edges))
    }
  }

  test("InMemoryGraphStore: n edges written one at a time in time linear in n", PerformanceTest) {
    LinearTime.assertLinear("upsertEdge, one at a time", graph(n), graph(4 * n)) { g =>
      val store = new InMemoryGraphStore(g.copy(edges = Nil))
      g.edges.foreach(store.upsertEdge)
    }
  }

  test("InMemoryGraphStore: the neighbours of every node in time linear in the graph", PerformanceTest) {
    LinearTime.assertLinear("getNeighbors of every node", graph(n), graph(4 * n)) { g =>
      val store = new InMemoryGraphStore(g)
      g.nodes.keys.foreach { id =>
        store.getNeighbors(id, Direction.Outgoing)
        store.getNeighbors(id, Direction.Incoming)
        store.getNeighbors(id, Direction.Both)
      }
    }
  }

  test("InMemoryGraphStore: stats, the densest node included, in time linear in the graph", PerformanceTest) {
    LinearTime.assertLinear("stats", graph(n), graph(4 * n))(g => new InMemoryGraphStore(g).stats())
  }

  test("InMemoryGraphStore: upsertAll in time linear in the graph", PerformanceTest) {
    LinearTime.assertLinear("in-memory upsertAll", graph(n), graph(4 * n))(g => new InMemoryGraphStore().upsertAll(g))
  }

  test("JsonGraphStore: upsertAll in time linear in the graph, one file write", PerformanceTest) {
    val dir = java.nio.file.Files.createTempDirectory("llm4s-graph-scaling-")
    val p   = dir.resolve("g.json")
    try
      LinearTime.assertLinear("JSON upsertAll", graph(n / 4), graph(n)) { g =>
        java.nio.file.Files.deleteIfExists(p)
        new JsonGraphStore(p).upsertAll(g)
      }
    finally {
      java.nio.file.Files.deleteIfExists(p)
      java.nio.file.Files.deleteIfExists(dir)
    }
  }

  // The scaling tests above are PerformanceTest, run by `sbt testPerformance`; this one stays in `sbt test` and fails
  // on a quadratic regression: 100k nodes and about 210k edges, where a scan of the edges per write or per lookup is
  // over 10^10 steps.
  test("InMemoryGraphStore and Graph: a 100k-node graph written edge by edge, then every lookup, inside the guard") {
    val big = graph(100000)
    LinearTime.timed("100k-node graph, edge by edge and every lookup", LinearTime.MegabyteHangGuard) {
      val store = new InMemoryGraphStore(big.copy(edges = Nil))
      big.edges.foreach(store.upsertEdge)
      big.nodes.keys.foreach(id => store.getNeighbors(id, Direction.Both))
      store.stats().map(_.edgeCount) shouldBe Right(big.edges.size.toLong)
      everyLookup(store.snapshot()) should be > 0
    }
  }
}
