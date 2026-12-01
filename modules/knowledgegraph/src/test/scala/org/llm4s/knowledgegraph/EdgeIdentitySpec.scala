package org.llm4s.knowledgegraph

import org.llm4s.knowledgegraph.extraction.{ DocumentSource, SourceTrackedGraph }
import org.llm4s.knowledgegraph.storage.{ Direction, InMemoryGraphStore, JsonGraphStore }
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, Path }

/**
 * Edge identity (#2977): an edge is identified by `(source, target, relationship)` in `Graph`, every store and the
 * provenance maps. Between two nodes there is at most one edge per relationship type and direction. `Graph.addEdge`
 * and `Graph.merge` combine a repeated edge into the first one, its properties merged with the later value winning; a
 * whole graph handed to a store is collapsed the same way. The store-level rules every store shares are in
 * `GraphStoreContract`.
 */
class EdgeIdentitySpec extends AnyFunSuite with Matchers {

  private val nodeA                    = Node("a", "Person")
  private val nodeB                    = Node("b", "Organization")
  private val nodes: Map[String, Node] = Map("a" -> nodeA, "b" -> nodeB)

  private def props(kv: (String, ujson.Value)*): Map[String, ujson.Value] = kv.toMap

  private def ok[A](r: org.llm4s.types.Result[A]): A = r.fold(e => fail(s"expected Right, got Left($e)"), identity)

  private def tempPath(): Path = Files.createTempDirectory("llm4s-edge-identity-").resolve("graph.json")

  // ─── Graph ────────────────────────────────────────────────────────────────

  test("Graph.addEdge combines a repeated (source, target, relationship) into the first edge, later values winning") {
    val graph = Graph.empty
      .addNode(nodeA)
      .addNode(nodeB)
      .addEdge(Edge("a", "b", "EMPLOYED_AT", props("since" -> ujson.Num(2019), "role" -> ujson.Str("dev"))))
      .addEdge(Edge("a", "b", "LIKES"))
      .addEdge(Edge("a", "b", "EMPLOYED_AT", props("since" -> ujson.Num(2020))))

    graph.edges shouldBe List(
      Edge("a", "b", "EMPLOYED_AT", props("since" -> ujson.Num(2020), "role" -> ujson.Str("dev"))),
      Edge("a", "b", "LIKES")
    )
  }

  test("SourceTrackedGraph.fromGraph collapses repeated edges, so its graph has one edge per provenance entry") {
    // an extractor builds its Graph with the bare constructor, which may repeat an edge
    val repeated = Graph(
      nodes,
      List(
        Edge("a", "b", "KNOWS", props("w" -> ujson.Num(1))),
        Edge("a", "b", "KNOWS", props("w" -> ujson.Num(2)))
      )
    )
    val tracked = SourceTrackedGraph.fromGraph(repeated, DocumentSource("doc-1"))
    tracked.graph.edges shouldBe List(Edge("a", "b", "KNOWS", props("w" -> ujson.Num(2))))
    tracked.edgeSources.keySet shouldBe Set(("a", "b", "KNOWS"))
  }

  test("EntityLinker folding two edges into one keeps the values of the edge that comes first in the graph") {
    val linkNodes = Map(
      "a" -> Node("a", "Person", props("name" -> ujson.Str("Alice"))),
      "b" -> Node("b", "Person", props("name" -> ujson.Str("alice"))),
      "c" -> Node("c", "Organization")
    )
    // b comes first in the edge list; a (the smaller id) becomes the canonical node
    val graph = Graph(
      linkNodes,
      List(
        Edge("b", "c", "WORKS_AT", props("since" -> ujson.Num(2019))),
        Edge("a", "c", "WORKS_AT", props("since" -> ujson.Num(2020)))
      )
    )
    val linked = ok(
      new org.llm4s.knowledgegraph.extraction.EntityLinker(None)
        .linkTracked(SourceTrackedGraph.fromGraph(graph, DocumentSource("d")))
    )
    linked.graph.edges shouldBe List(Edge("a", "c", "WORKS_AT", props("since" -> ujson.Num(2019))))
  }

  test("Graph.addEdge keeps edges apart that differ in relationship type or direction") {
    val graph = Graph(nodes, Nil)
      .addEdge(Edge("a", "b", "KNOWS"))
      .addEdge(Edge("a", "b", "LIKES"))
      .addEdge(Edge("b", "a", "KNOWS"))

    graph.edges shouldBe List(Edge("a", "b", "KNOWS"), Edge("a", "b", "LIKES"), Edge("b", "a", "KNOWS"))
  }

  test("Graph.addEdge of an identical edge leaves the graph unchanged") {
    val graph = Graph(nodes, List(Edge("a", "b", "KNOWS", props("w" -> ujson.Num(1)))))
    graph.addEdge(Edge("a", "b", "KNOWS", props("w" -> ujson.Num(1)))) shouldBe graph
  }

  test("Graph.merge keeps one edge per (source, target, relationship), properties merged, the other graph winning") {
    val g1 = Graph(nodes, List(Edge("a", "b", "KNOWS", props("w" -> ujson.Num(1), "x" -> ujson.Num(1)))))
    val g2 = Graph(nodes, List(Edge("a", "b", "KNOWS", props("w" -> ujson.Num(2))), Edge("a", "b", "LIKES")))

    g1.merge(g2).edges shouldBe List(
      Edge("a", "b", "KNOWS", props("w" -> ujson.Num(2), "x" -> ujson.Num(1))),
      Edge("a", "b", "LIKES")
    )
  }

  test("Graph.merge collapses repeated edges a graph was built with") {
    val built = Graph(
      nodes,
      List(
        Edge("a", "b", "KNOWS", props("w" -> ujson.Num(1))),
        Edge("b", "a", "KNOWS"),
        Edge("a", "b", "KNOWS", props("w" -> ujson.Num(2)))
      )
    )

    built.merge(Graph.empty).edges shouldBe List(
      Edge("a", "b", "KNOWS", props("w" -> ujson.Num(2))),
      Edge("b", "a", "KNOWS")
    )
    Graph.empty.merge(built).edges shouldBe built.merge(Graph.empty).edges
  }

  test("Graph.merge merges a same-id node's properties instead of dropping the first graph's") {
    val g1 = Graph(Map("a" -> Node("a", "Person", props("name" -> ujson.Str("Alice"), "age" -> ujson.Num(30)))), Nil)
    val g2 = Graph(Map("a" -> Node("a", "Employee", props("name" -> ujson.Str("Alice Smith")))), Nil)

    g1.merge(g2).nodes shouldBe Map(
      "a" -> Node("a", "Employee", props("name" -> ujson.Str("Alice Smith"), "age" -> ujson.Num(30)))
    )
  }

  test("SourceTrackedGraph keeps one edge and one provenance entry for a repeated edge") {
    val doc = DocumentSource("doc1")
    val g1  = Graph(nodes, List(Edge("a", "b", "KNOWS", props("w" -> ujson.Num(1)))))
    val g2  = Graph(nodes, List(Edge("a", "b", "KNOWS", props("w" -> ujson.Num(2)))))

    val tracked = SourceTrackedGraph.empty.addDocument(g1, doc).addDocument(g2, doc)

    tracked.graph.edges shouldBe List(Edge("doc1__a", "doc1__b", "KNOWS", props("w" -> ujson.Num(2))))
    tracked.edgeSources.keySet shouldBe Set(("doc1__a", "doc1__b", "KNOWS"))
    tracked.getEdgeSources("doc1__a", "doc1__b", "KNOWS") shouldBe Set(doc)
  }

  // ─── InMemoryGraphStore ───────────────────────────────────────────────────

  test("InMemoryGraphStore(initialGraph) collapses repeated edges as Graph.merge does") {
    val store = new InMemoryGraphStore(
      Graph(
        nodes,
        List(
          Edge("a", "b", "KNOWS", props("w" -> ujson.Num(1), "x" -> ujson.Num(1))),
          Edge("a", "b", "LIKES"),
          Edge("a", "b", "KNOWS", props("w" -> ujson.Num(2)))
        )
      )
    )

    ok(store.loadAll()).edges shouldBe List(
      Edge("a", "b", "KNOWS", props("w" -> ujson.Num(2), "x" -> ujson.Num(1))),
      Edge("a", "b", "LIKES")
    )
    ok(store.stats()).edgeCount shouldBe 2L
    ok(store.getNeighbors("a", Direction.Outgoing)).map(_.edge.relationship) shouldBe Seq("KNOWS", "LIKES")

    ok(store.deleteEdge("a", "b", "KNOWS"))
    ok(store.loadAll()).edges shouldBe List(Edge("a", "b", "LIKES"))
  }

  test("InMemoryGraphStore.fromGraph collapses repeated edges and refuses what JsonGraphStore.save refuses") {
    val store = ok(
      InMemoryGraphStore.fromGraph(
        Graph(nodes, List(Edge("a", "b", "KNOWS", props("w" -> ujson.Num(1))), Edge("a", "b", "KNOWS")))
      )
    )
    ok(store.loadAll()).edges shouldBe List(Edge("a", "b", "KNOWS", props("w" -> ujson.Num(1))))

    InMemoryGraphStore.fromGraph(Graph(Map("a" -> nodeA), List(Edge("a", "missing", "KNOWS")))) shouldBe a[Left[_, _]]
    InMemoryGraphStore.fromGraph(Graph(nodes, List(Edge("a", "b", " ")))) shouldBe a[Left[_, _]]
  }

  test("Edge.key is (source, target, relationship), the key SourceTrackedGraph.edgeSources uses") {
    val edge = Edge("a", "b", "KNOWS", props("w" -> ujson.Num(1)))
    edge.key shouldBe (("a", "b", "KNOWS"))
    edge.key shouldBe edge.copy(properties = Map.empty).key
    val tracked = SourceTrackedGraph.fromGraph(Graph(nodes, List(edge)), DocumentSource("d"))
    tracked.edgeSources.keySet shouldBe Set(edge.key)
  }

  // ─── JsonGraphStore ───────────────────────────────────────────────────────

  test("JsonGraphStore file format is unchanged: nodes, then edges of source, target, relationship, properties") {
    // The expected text is what the code before #2977 wrote for this graph (it has no repeated edges); the identity
    // rule changes no field of the file.
    val path  = tempPath()
    val store = new JsonGraphStore(path)
    val graph = Graph(
      Map(
        "a" -> Node("a", "Person", props("name" -> ujson.Str("Alice"))),
        "b" -> Node("b", "Organization")
      ),
      List(Edge("a", "b", "EMPLOYED_AT", props("since" -> ujson.Num(2020))), Edge("a", "b", "LIKES"))
    )
    ok(store.save(graph))

    val expected =
      """{
        |  "nodes": [
        |    {
        |      "id": "a",
        |      "label": "Person",
        |      "properties": {
        |        "name": "Alice"
        |      }
        |    },
        |    {
        |      "id": "b",
        |      "label": "Organization",
        |      "properties": {}
        |    }
        |  ],
        |  "edges": [
        |    {
        |      "source": "a",
        |      "target": "b",
        |      "relationship": "EMPLOYED_AT",
        |      "properties": {
        |        "since": 2020
        |      }
        |    },
        |    {
        |      "source": "a",
        |      "target": "b",
        |      "relationship": "LIKES",
        |      "properties": {}
        |    }
        |  ]
        |}""".stripMargin
    new String(Files.readAllBytes(path), StandardCharsets.UTF_8) shouldBe expected
  }

  test("JsonGraphStore loads a file written before #2977 with a repeated edge as one edge, merged") {
    val path = tempPath()
    val file =
      """{"nodes": [{"id": "a", "label": "Person", "properties": {}}, {"id": "b", "label": "Organization"}],
        | "edges": [
        |  {"source": "a", "target": "b", "relationship": "EMPLOYED_AT", "properties": {"since": 2019, "role": "dev"}},
        |  {"source": "a", "target": "b", "relationship": "LIKES", "properties": {}},
        |  {"source": "a", "target": "b", "relationship": "EMPLOYED_AT", "properties": {"since": 2020}}
        | ]}""".stripMargin
    Files.write(path, file.getBytes(StandardCharsets.UTF_8))

    val store = new JsonGraphStore(path)
    ok(store.loadAll()).edges shouldBe List(
      Edge("a", "b", "EMPLOYED_AT", props("since" -> ujson.Num(2020), "role" -> ujson.Str("dev"))),
      Edge("a", "b", "LIKES")
    )
    ok(store.stats()).edgeCount shouldBe 2L
  }

  test("JsonGraphStore.save writes one edge per (source, target, relationship) and a reload agrees") {
    val path  = tempPath()
    val store = new JsonGraphStore(path)
    ok(
      store.save(
        Graph(
          nodes,
          List(Edge("a", "b", "KNOWS", props("w" -> ujson.Num(1))), Edge("a", "b", "KNOWS", props("w" -> ujson.Num(2))))
        )
      )
    )

    val expected = List(Edge("a", "b", "KNOWS", props("w" -> ujson.Num(2))))
    ok(store.loadAll()).edges shouldBe expected
    ok(new JsonGraphStore(path).loadAll()).edges shouldBe expected
    ujson.read(Files.readAllBytes(path))("edges").arr should have size 1
  }

  test("JsonGraphStore round-trips two edges between the same nodes with different types, and removes one of them") {
    val path  = tempPath()
    val store = new JsonGraphStore(path)
    ok(store.upsertNode(nodeA))
    ok(store.upsertNode(nodeB))
    ok(store.upsertEdge(Edge("a", "b", "EMPLOYED_AT", props("since" -> ujson.Num(2019)))))
    ok(store.upsertEdge(Edge("a", "b", "CONSULTS_FOR", props("since" -> ujson.Num(2021)))))
    ok(store.upsertEdge(Edge("a", "b", "EMPLOYED_AT", props("since" -> ujson.Num(2020)))))

    val reloaded = new JsonGraphStore(path)
    ok(reloaded.loadAll()).edges.toSet shouldBe Set(
      Edge("a", "b", "EMPLOYED_AT", props("since" -> ujson.Num(2020))),
      Edge("a", "b", "CONSULTS_FOR", props("since" -> ujson.Num(2021)))
    )

    ok(reloaded.deleteEdge("a", "b", "EMPLOYED_AT"))
    ok(new JsonGraphStore(path).loadAll()).edges shouldBe List(
      Edge("a", "b", "CONSULTS_FOR", props("since" -> ujson.Num(2021)))
    )
  }
}
