package org.llm4s.knowledgegraph.storage

import org.llm4s.knowledgegraph.{ DocumentProvenance, Edge, Graph, Node }
import org.llm4s.knowledgegraph.extraction.SourceTrackedGraph
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

/**
 * The behaviour every [[GraphStore]] shares, as its Scaladoc states it (#2970). A store's spec extends this and
 * supplies a fresh, empty store per test; `InMemoryGraphStoreContractSpec` and `JsonGraphStoreContractSpec` run it
 * here, and `Neo4jGraphStoreContractSpec` (`modules/it`, `@Docker`) runs it against a live Neo4j.
 *
 * Uses only main classes and ScalaTest: `modules/it` compiles this file into its own tests (`Test / unmanagedSources`
 * in `build.sbt`) rather than depending on this module's tests.
 */
abstract class GraphStoreContract extends AnyFunSuite with Matchers {

  /** The store's name, appended to each test's name. */
  protected def storeName: String

  /** Runs `body` against a fresh, empty store. */
  protected def withStore(body: GraphStore => Unit): Unit

  protected def contract(testName: String)(body: GraphStore => Unit): Unit =
    test(s"$testName ($storeName)")(withStore(body))

  private def ok[A](r: org.llm4s.types.Result[A]): A = r.fold(e => fail(s"expected Right, got Left($e)"), identity)

  contract("CRUD: insert and retrieve node") { store =>
    val node = Node("1", "Person", Map("name" -> ujson.Str("Alice")))
    store.upsertNode(node) shouldBe Right(())

    val retrieved = store.getNode("1")
    retrieved shouldBe Right(Some(node))
  }

  contract("CRUD: update existing node") { store =>
    val node1 = Node("1", "Person", Map("name" -> ujson.Str("Alice")))
    val node2 = Node("1", "Person", Map("name" -> ujson.Str("Alicia")))

    store.upsertNode(node1) shouldBe Right(())
    store.upsertNode(node2) shouldBe Right(())

    val updated = store.getNode("1")
    updated.toOption.get.flatMap(_.properties.get("name")) shouldBe Some(ujson.Str("Alicia"))
  }

  contract("CRUD: return None for non-existent node") { store =>
    val result = store.getNode("non-existent")
    result shouldBe Right(None)
  }

  contract("Edge: reject edge with missing source") { store =>
    val target = Node("2", "B")
    store.upsertNode(target)

    val edge   = Edge("1", "2", "EDGE")
    val result = store.upsertEdge(edge)

    result shouldBe a[Left[_, _]]
  }

  contract("Edge: reject edge with missing target") { store =>
    val source = Node("1", "A")
    store.upsertNode(source)

    val edge   = Edge("1", "2", "EDGE")
    val result = store.upsertEdge(edge)

    result shouldBe a[Left[_, _]]
  }

  contract("Edge: create edge between existing nodes") { store =>
    store.upsertNode(Node("1", "A"))
    store.upsertNode(Node("2", "B"))

    val result = store.upsertEdge(Edge("1", "2", "EDGE"))
    result shouldBe Right(())
  }

  contract("Neighbors: Direction.Outgoing returns targets") { store =>
    store.upsertNode(Node("1", "A"))
    store.upsertNode(Node("2", "B"))
    store.upsertNode(Node("3", "C"))
    store.upsertEdge(Edge("1", "2", "EDGE"))
    store.upsertEdge(Edge("1", "3", "EDGE"))

    val neighbors = store.getNeighbors("1", Direction.Outgoing)
    val ids       = neighbors.toOption.get.map(_.node.id).toSet

    ids shouldBe Set("2", "3")
  }

  contract("Neighbors: Direction.Incoming returns sources") { store =>
    store.upsertNode(Node("1", "A"))
    store.upsertNode(Node("2", "B"))
    store.upsertNode(Node("3", "C"))
    store.upsertEdge(Edge("2", "1", "EDGE"))
    store.upsertEdge(Edge("3", "1", "EDGE"))

    val neighbors = store.getNeighbors("1", Direction.Incoming)
    val ids       = neighbors.toOption.get.map(_.node.id).toSet

    ids shouldBe Set("2", "3")
  }

  contract("Neighbors: Direction.Both returns all adjacent") { store =>
    store.upsertNode(Node("1", "A"))
    store.upsertNode(Node("2", "B"))
    store.upsertNode(Node("3", "C"))
    store.upsertNode(Node("4", "D"))
    store.upsertEdge(Edge("1", "2", "EDGE"))
    store.upsertEdge(Edge("3", "1", "EDGE"))

    val neighbors = store.getNeighbors("1", Direction.Both)
    val ids       = neighbors.toOption.get.map(_.node.id).toSet

    ids shouldBe Set("2", "3")
  }

  contract("Query: filter by node label") { store =>
    store.upsertNode(Node("1", "Person", Map("name" -> ujson.Str("Alice"))))
    store.upsertNode(Node("2", "Organization", Map("name" -> ujson.Str("ACME"))))

    val result = store.query(GraphFilter(nodeLabel = Some("Person")))
    result.toOption.get.nodes.keys.toSet shouldBe Set("1")
  }

  contract("Query: filter by property value (string)") { store =>
    store.upsertNode(Node("1", "Person", Map("city" -> ujson.Str("NYC"))))
    store.upsertNode(Node("2", "Person", Map("city" -> ujson.Str("LA"))))

    val result = store.query(GraphFilter(propertyKey = Some("city"), propertyValue = Some("NYC")))
    result.toOption.get.nodes.keys.toSet shouldBe Set("1")
  }

  contract("Query: filter by property value (number)") { store =>
    store.upsertNode(Node("1", "Person", Map("age" -> ujson.Num(30))))
    store.upsertNode(Node("2", "Person", Map("age" -> ujson.Num(25))))

    val result = store.query(GraphFilter(propertyKey = Some("age"), propertyValue = Some("30")))
    result.toOption.get.nodes.keys.toSet shouldBe Set("1")
  }

  contract("Query: filter by relationship type") { store =>
    store.upsertNode(Node("1", "A"))
    store.upsertNode(Node("2", "B"))
    store.upsertNode(Node("3", "C"))
    store.upsertEdge(Edge("1", "2", "KNOWS"))
    store.upsertEdge(Edge("1", "3", "WORKS_FOR"))

    val result = store.query(GraphFilter(relationshipType = Some("KNOWS")))
    result.toOption.get.edges.size shouldBe 1
    result.toOption.get.edges.head.relationship shouldBe "KNOWS"
  }

  contract("Traverse: handle non-existent start node") { store =>
    val result = store.traverse("non-existent")
    result shouldBe Right(Seq())
  }

  contract("Traverse: single node graph") { store =>
    store.upsertNode(Node("1", "A"))

    val result = store.traverse("1")
    result.toOption.get.map(_.id) shouldBe Seq("1")
  }

  contract("Traverse: BFS order in linear chain") { store =>
    store.upsertNode(Node("1", "A"))
    store.upsertNode(Node("2", "B"))
    store.upsertNode(Node("3", "C"))
    store.upsertNode(Node("4", "D"))
    store.upsertEdge(Edge("1", "2", "E"))
    store.upsertEdge(Edge("2", "3", "E"))
    store.upsertEdge(Edge("3", "4", "E"))

    val result = store.traverse("1")
    result.toOption.get.map(_.id) shouldBe Seq("1", "2", "3", "4")
  }

  contract("Traverse: BFS order in branching graph") { store =>
    //     1
    //    / \
    //   2   3
    //  /
    // 4
    store.upsertNode(Node("1", "A"))
    store.upsertNode(Node("2", "B"))
    store.upsertNode(Node("3", "C"))
    store.upsertNode(Node("4", "D"))
    store.upsertEdge(Edge("1", "2", "E"))
    store.upsertEdge(Edge("1", "3", "E"))
    store.upsertEdge(Edge("2", "4", "E"))

    val result = store.traverse("1")
    val ids    = result.toOption.get.map(_.id)

    // BFS: level 0 = [1], level 1 = [2,3], level 2 = [4]
    ids.head shouldBe "1"
    ids.indexOf("2") should be < ids.indexOf("4")
    ids.indexOf("3") should be < ids.indexOf("4")
  }

  contract("Traverse: respects maxDepth") { store =>
    store.upsertNode(Node("1", "A"))
    store.upsertNode(Node("2", "B"))
    store.upsertNode(Node("3", "C"))
    store.upsertNode(Node("4", "D"))
    store.upsertEdge(Edge("1", "2", "E"))
    store.upsertEdge(Edge("2", "3", "E"))
    store.upsertEdge(Edge("3", "4", "E"))

    val result = store.traverse("1", TraversalConfig(maxDepth = 2))
    val ids    = result.toOption.get.map(_.id).toSet

    // Depth 2: nodes at distance 0, 1, 2 from node 1
    ids shouldBe Set("1", "2", "3")
  }

  contract("Traverse: Direction.Outgoing only follows outgoing edges") { store =>
    store.upsertNode(Node("1", "A"))
    store.upsertNode(Node("2", "B"))
    store.upsertNode(Node("3", "C"))
    store.upsertEdge(Edge("1", "2", "E"))
    store.upsertEdge(Edge("3", "1", "E"))

    val result = store.traverse("1", TraversalConfig(direction = Direction.Outgoing))
    val ids    = result.toOption.get.map(_.id).toSet

    ids shouldBe Set("1", "2")
  }

  contract("Traverse: Direction.Incoming only follows incoming edges") { store =>
    store.upsertNode(Node("1", "A"))
    store.upsertNode(Node("2", "B"))
    store.upsertNode(Node("3", "C"))
    store.upsertEdge(Edge("2", "1", "E"))
    store.upsertEdge(Edge("1", "3", "E"))

    val result = store.traverse("1", TraversalConfig(direction = Direction.Incoming))
    val ids    = result.toOption.get.map(_.id).toSet

    ids shouldBe Set("1", "2")
  }

  contract("Traverse: handles cycles correctly (no infinite loop)") { store =>
    store.upsertNode(Node("1", "A"))
    store.upsertNode(Node("2", "B"))
    store.upsertNode(Node("3", "C"))
    store.upsertEdge(Edge("1", "2", "E"))
    store.upsertEdge(Edge("2", "3", "E"))
    store.upsertEdge(Edge("3", "1", "E"))

    val result = store.traverse("1")
    val ids    = result.toOption.get.map(_.id)

    // Each node visited exactly once
    ids.distinct should have size 3
    ids should have size 3
  }

  contract("Delete: remove node and cleanup edges") { store =>
    store.upsertNode(Node("1", "A"))
    store.upsertNode(Node("2", "B"))
    store.upsertNode(Node("3", "C"))
    store.upsertEdge(Edge("1", "2", "E"))
    store.upsertEdge(Edge("1", "3", "E"))

    store.deleteNode("1") shouldBe Right(())

    store.getNode("1") shouldBe Right(None)
    // Edges from deleted node should be gone
    val n2Incoming = store.getNeighbors("2", Direction.Incoming)
    n2Incoming.toOption.get.map(_.node.id) should not contain "1"
  }

  contract("Delete: remove specific edge") { store =>
    store.upsertNode(Node("1", "A"))
    store.upsertNode(Node("2", "B"))
    store.upsertEdge(Edge("1", "2", "KNOWS"))
    store.upsertEdge(Edge("1", "2", "WORKS_WITH"))

    store.deleteEdge("1", "2", "KNOWS") shouldBe Right(())

    val neighbors     = store.getNeighbors("1")
    val relationships = neighbors.toOption.get.map(_.edge.relationship)
    relationships should contain("WORKS_WITH")
    relationships should not contain "KNOWS"
  }

  contract("Stats: accurate node count") { store =>
    (1 to 5).foreach(i => store.upsertNode(Node(i.toString, s"Node$i")))

    val stats = store.stats()
    stats.toOption.get.nodeCount shouldBe 5L
  }

  contract("Stats: accurate edge count") { store =>
    (1 to 3).foreach(i => store.upsertNode(Node(i.toString, s"Node$i")))
    store.upsertEdge(Edge("1", "2", "E"))
    store.upsertEdge(Edge("2", "3", "E"))
    store.upsertEdge(Edge("1", "3", "E"))

    val stats = store.stats()
    stats.toOption.get.edgeCount shouldBe 3L
  }

  contract("Stats: correct average degree") { store =>
    // Create star: node 1 has degree 2, nodes 2,3 have degree 1 each
    store.upsertNode(Node("1", "A"))
    store.upsertNode(Node("2", "B"))
    store.upsertNode(Node("3", "C"))
    store.upsertEdge(Edge("1", "2", "E"))
    store.upsertEdge(Edge("1", "3", "E"))

    val stats = store.stats()
    // Total degree = 2 + 1 + 1 = 4, avg = 4 / 3 ~ 1.33
    stats.toOption.get.averageDegree shouldBe (4.0 / 3.0)
  }

  contract("LoadAll: return complete graph") { store =>
    store.upsertNode(Node("1", "A"))
    store.upsertNode(Node("2", "B"))
    store.upsertEdge(Edge("1", "2", "E"))

    val graph = store.loadAll()
    graph.toOption.get.nodes.size shouldBe 2
    graph.toOption.get.edges.size shouldBe 1
  }

  contract("Consistency: property values preserved") { store =>
    val props = Map(
      "str"  -> ujson.Str("hello"),
      "num"  -> ujson.Num(42),
      "bool" -> ujson.Bool(true)
    )
    val node = Node("1", "Test", props)
    store.upsertNode(node)

    val retrieved = store.getNode("1").toOption.get.get
    retrieved.properties("str") shouldBe ujson.Str("hello")
    retrieved.properties("num") shouldBe ujson.Num(42)
    retrieved.properties("bool") shouldBe ujson.Bool(true)
  }

  contract("Error handling: undefined start node returns empty") { store =>
    store.upsertNode(Node("1", "A"))

    val result = store.traverse("undefined-node")
    result shouldBe Right(Seq())
  }

  contract("Error handling: empty neighbors for isolated node") { store =>
    store.upsertNode(Node("1", "A"))

    val neighbors = store.getNeighbors("1")
    neighbors shouldBe Right(Seq())
  }

  // ─── #2970: the points on which Neo4jGraphStore used to differ ─────────────────────────────

  private val awkwardTypes =
    Seq("WORKS FOR", "works-for", "3D_PRINTS", "emploie\u00e0", "\u52b4\u50cd", "a`b", "x]->(y)")

  contract("Edge: any non-empty relationship type is written, read, filtered on and deleted") { store =>
    ok(store.upsertNode(Node("1", "A")))
    ok(store.upsertNode(Node("2", "B")))
    awkwardTypes.foreach(t => store.upsertEdge(Edge("1", "2", t)) shouldBe Right(()))
    ok(store.getNeighbors("1", Direction.Outgoing)).map(_.edge.relationship).toSet shouldBe awkwardTypes.toSet
    ok(store.loadAll()).edges.map(_.relationship).toSet shouldBe awkwardTypes.toSet
    awkwardTypes.foreach { t =>
      ok(store.query(GraphFilter(relationshipType = Some(t)))).edges.map(_.relationship) shouldBe List(t)
    }
    awkwardTypes.foreach(t => store.deleteEdge("1", "2", t) shouldBe Right(()))
    ok(store.loadAll()).edges shouldBe empty
  }

  // ─── #3334: an empty or whitespace-only relationship type is refused ─────────────────────

  private val blankTypes = Seq("", " ", "\t", " \n ")

  contract("Edge: an empty or whitespace-only relationship type is refused, and nothing is written") { store =>
    ok(store.upsertNode(Node("1", "A")))
    ok(store.upsertNode(Node("2", "B")))
    blankTypes.foreach(t => store.upsertEdge(Edge("1", "2", t)) shouldBe a[Left[_, _]])
    ok(store.loadAll()).edges shouldBe empty
    ok(store.stats()).edgeCount shouldBe 0L
  }

  contract("Query: an empty or whitespace-only relationshipType filter is a Left") { store =>
    ok(store.upsertNode(Node("1", "A")))
    ok(store.upsertNode(Node("2", "B")))
    ok(store.upsertEdge(Edge("1", "2", "KNOWS")))
    blankTypes.foreach(t => store.query(GraphFilter(relationshipType = Some(t))) shouldBe a[Left[_, _]])
  }

  contract("Edge: deleting an edge that does not exist is a Right, whatever its type") { store =>
    ok(store.upsertNode(Node("1", "A")))
    store.deleteEdge("1", "2", "WORKS FOR") shouldBe Right(())
    store.deleteEdge("missing", "also-missing", "x-y") shouldBe Right(())
    store.deleteNode("missing") shouldBe Right(())
  }

  contract("Edge: one edge per type between two nodes, re-upserted in place; different types are kept apart") { store =>
    ok(store.upsertNode(Node("1", "A")))
    ok(store.upsertNode(Node("2", "B")))
    ok(store.upsertEdge(Edge("1", "2", "KNOWS", Map("w" -> ujson.Num(1)))))
    ok(store.upsertEdge(Edge("1", "2", "KNOWS", Map("w" -> ujson.Num(2)))))
    ok(store.upsertEdge(Edge("1", "2", "LIKES")))
    ok(store.upsertEdge(Edge("2", "1", "KNOWS")))
    val edges = ok(store.loadAll()).edges
    edges should have size 3
    edges.filter(e => e.source == "1" && e.relationship == "KNOWS").map(_.properties) shouldBe List(
      Map("w" -> ujson.Num(2))
    )
    ok(store.stats()).edgeCount shouldBe 3L
  }

  // Edge identity is (source, target, relationship) in every store (#2977)

  contract("Edge identity: a re-upsert replaces the edge whole, so a property it leaves out is gone") { store =>
    ok(store.upsertNode(Node("1", "A")))
    ok(store.upsertNode(Node("2", "B")))
    ok(store.upsertEdge(Edge("1", "2", "EMPLOYED_AT", Map("since" -> ujson.Num(2019), "role" -> ujson.Str("dev")))))
    ok(store.upsertEdge(Edge("1", "2", "EMPLOYED_AT", Map("since" -> ujson.Num(2020)))))
    ok(store.loadAll()).edges shouldBe List(Edge("1", "2", "EMPLOYED_AT", Map("since" -> ujson.Num(2020))))
    ok(store.getNeighbors("1", Direction.Outgoing)).map(_.edge) shouldBe
      Seq(Edge("1", "2", "EMPLOYED_AT", Map("since" -> ujson.Num(2020))))
  }

  contract("Edge identity: deleting one of two edges between the same nodes keeps the other and its properties") {
    store =>
      ok(store.upsertNode(Node("1", "A")))
      ok(store.upsertNode(Node("2", "B")))
      ok(store.upsertEdge(Edge("1", "2", "EMPLOYED_AT", Map("since" -> ujson.Num(2019)))))
      ok(store.upsertEdge(Edge("1", "2", "CONSULTS_FOR", Map("since" -> ujson.Num(2021)))))
      ok(store.upsertEdge(Edge("2", "1", "EMPLOYED_AT")))
      ok(store.deleteEdge("1", "2", "EMPLOYED_AT"))
      ok(store.loadAll()).edges.toSet shouldBe Set(
        Edge("1", "2", "CONSULTS_FOR", Map("since" -> ujson.Num(2021))),
        Edge("2", "1", "EMPLOYED_AT")
      )
      ok(store.stats()).edgeCount shouldBe 2L
  }

  contract("Edge identity: the relationship type is matched exactly, case included") { store =>
    ok(store.upsertNode(Node("1", "A")))
    ok(store.upsertNode(Node("2", "B")))
    ok(store.upsertEdge(Edge("1", "2", "KNOWS")))
    ok(store.upsertEdge(Edge("1", "2", "knows")))
    ok(store.loadAll()).edges.map(_.relationship).toSet shouldBe Set("KNOWS", "knows")
    ok(store.deleteEdge("1", "2", "knows"))
    ok(store.loadAll()).edges.map(_.relationship) shouldBe List("KNOWS")
  }

  contract("Neighbors: a self-loop is returned once in every direction") { store =>
    ok(store.upsertNode(Node("1", "A")))
    ok(store.upsertNode(Node("2", "B")))
    ok(store.upsertEdge(Edge("1", "1", "SELF")))
    ok(store.upsertEdge(Edge("1", "2", "E")))
    Seq(Direction.Outgoing, Direction.Incoming, Direction.Both).foreach { d =>
      val selfLoops = ok(store.getNeighbors("1", d)).filter(_.node.id == "1")
      selfLoops.map(_.edge) shouldBe Seq(Edge("1", "1", "SELF"))
    }
    ok(store.getNeighbors("1", Direction.Both)).map(_.node.id).toSet shouldBe Set("1", "2")
  }

  contract("Traverse: a self-loop does not repeat the node") { store =>
    ok(store.upsertNode(Node("1", "A")))
    ok(store.upsertNode(Node("2", "B")))
    ok(store.upsertEdge(Edge("1", "1", "SELF")))
    ok(store.upsertEdge(Edge("1", "2", "E")))
    ok(store.traverse("1")).map(_.id) shouldBe Seq("1", "2")
  }

  contract("Traverse: by depth, and by id within one depth, whatever the insertion order") { store =>
    Seq("root", "c", "a", "b", "z", "y").foreach(id => ok(store.upsertNode(Node(id, "N"))))
    ok(store.upsertEdge(Edge("root", "c", "E")))
    ok(store.upsertEdge(Edge("root", "a", "E")))
    ok(store.upsertEdge(Edge("b", "root", "E")))
    ok(store.upsertEdge(Edge("c", "y", "E")))
    ok(store.upsertEdge(Edge("a", "z", "E")))
    ok(store.traverse("root")).map(_.id) shouldBe Seq("root", "a", "b", "c", "y", "z")
    ok(store.traverse("root", TraversalConfig(direction = Direction.Outgoing))).map(_.id) shouldBe
      Seq("root", "a", "c", "y", "z")
  }

  contract("Traverse: a start node in visitedNodeIds yields nothing, and visited nodes are not traversed through") {
    store =>
      Seq("1", "2", "3").foreach(id => ok(store.upsertNode(Node(id, "N"))))
      ok(store.upsertEdge(Edge("1", "2", "E")))
      ok(store.upsertEdge(Edge("2", "3", "E")))
      ok(store.traverse("1", TraversalConfig(visitedNodeIds = Set("1")))) shouldBe empty
      ok(store.traverse("1", TraversalConfig(visitedNodeIds = Set("2")))).map(_.id) shouldBe Seq("1")
  }

  contract("Stats: averageDegree is 2E/V and a self-loop counts once towards the densest node") { store =>
    Seq("a", "b", "c").foreach(id => ok(store.upsertNode(Node(id, "N"))))
    ok(store.upsertEdge(Edge("b", "b", "SELF")))
    ok(store.upsertEdge(Edge("a", "c", "E")))
    val stats = ok(store.stats())
    stats.edgeCount shouldBe 2L
    stats.averageDegree shouldBe (4.0 / 3.0)
    // a, b and c each have one incident edge: the tie goes to the smallest id
    stats.densestNodeId shouldBe Some("a")
  }

  contract("Stats: the densest node is the one with the most incident edges") { store =>
    Seq("a", "b", "c").foreach(id => ok(store.upsertNode(Node(id, "N"))))
    ok(store.upsertEdge(Edge("a", "c", "E")))
    ok(store.upsertEdge(Edge("b", "c", "E")))
    ok(store.stats()).densestNodeId shouldBe Some("c")
  }

  contract("Stats: an empty store")(store => ok(store.stats()) shouldBe GraphStats(0L, 0L, 0.0, None))

  // schema(maxEntries): the labels and relationship types the store holds, without loading the graph (#3336)
  contract("Schema: an empty store")(store => ok(store.schema(10)) shouldBe GraphSchema.empty)

  contract("Schema: distinct labels and relationship types, sorted, with a pattern per type") { store =>
    ok(store.upsertNode(Node("a", "Person", Map("name" -> ujson.Str("Alice"), "age" -> ujson.Num(30)))))
    ok(store.upsertNode(Node("b", "Person", Map("name" -> ujson.Str("Bob"), "age" -> ujson.Num(40)))))
    ok(store.upsertNode(Node("c", "Organization", Map("name" -> ujson.Str("Acme")))))
    ok(store.upsertEdge(Edge("a", "b", "KNOWS")))
    ok(store.upsertEdge(Edge("b", "a", "KNOWS")))
    ok(store.upsertEdge(Edge("a", "c", "WORKS_FOR")))
    val s = ok(store.schema(10))
    s.nodeLabels shouldBe Seq("Organization", "Person")
    s.relationshipTypes shouldBe Seq("KNOWS", "WORKS_FOR")
    s.propertyKeys shouldBe Map("Organization" -> Seq("name"), "Person" -> Seq("age", "name"))
    s.edgePatterns shouldBe Seq(
      EdgePattern("Person", "KNOWS", "Person"),
      EdgePattern("Person", "WORKS_FOR", "Organization")
    )
    s.labelsTruncated shouldBe false
    s.relationshipTypesTruncated shouldBe false
  }

  contract("Schema: at most maxEntries labels, types and property keys, saying when it cut") { store =>
    (0 until 4).foreach { i =>
      ok(store.upsertNode(Node(s"n$i", s"L$i", (0 until 4).map(k => s"k$k" -> ujson.Str("v")).toMap)))
    }
    (0 until 3).foreach(i => ok(store.upsertEdge(Edge(s"n$i", s"n${i + 1}", s"R$i"))))
    val cut = ok(store.schema(2))
    cut.nodeLabels shouldBe Seq("L0", "L1")
    cut.relationshipTypes shouldBe Seq("R0", "R1")
    cut.propertyKeys shouldBe Map("L0" -> Seq("k0", "k1"), "L1" -> Seq("k0", "k1"))
    cut.edgePatterns shouldBe Seq(EdgePattern("L0", "R0", "L1"), EdgePattern("L1", "R1", "L2"))
    cut.labelsTruncated shouldBe true
    cut.relationshipTypesTruncated shouldBe true

    val exact = ok(store.schema(4))
    exact.nodeLabels should have size 4
    exact.relationshipTypes should have size 3
    exact.labelsTruncated shouldBe false
    exact.relationshipTypesTruncated shouldBe false
  }

  contract("Schema: a deleted node's label and a deleted edge's type are no longer listed") { store =>
    ok(store.upsertNode(Node("1", "Person")))
    ok(store.upsertNode(Node("2", "Robot")))
    ok(store.upsertEdge(Edge("1", "2", "BUILT")))
    ok(store.upsertEdge(Edge("1", "1", "SELF")))
    ok(store.deleteEdge("1", "2", "BUILT"))
    ok(store.schema(10)).relationshipTypes shouldBe Seq("SELF")
    ok(store.deleteNode("2"))
    val s = ok(store.schema(10))
    s.nodeLabels shouldBe Seq("Person")
    s.edgePatterns shouldBe Seq(EdgePattern("Person", "SELF", "Person"))
  }

  contract("Schema: maxEntries below 1 is a Left")(store => store.schema(0) shouldBe a[Left[_, _]])

  contract("Schema: a maxEntries of Int.MaxValue lists everything, cutting nothing (#4023)") { store =>
    ok(store.upsertNode(Node("a", "Person", Map("name" -> ujson.Str("Alice")))))
    ok(store.upsertNode(Node("b", "Organization", Map("name" -> ujson.Str("Acme")))))
    ok(store.upsertEdge(Edge("a", "b", "WORKS_FOR")))
    ok(store.upsertEdge(Edge("a", "a", "SELF")))
    val s = ok(store.schema(Int.MaxValue))
    s.nodeLabels shouldBe Seq("Organization", "Person")
    s.relationshipTypes shouldBe Seq("SELF", "WORKS_FOR")
    s.propertyKeys shouldBe Map("Organization" -> Seq("name"), "Person" -> Seq("name"))
    s.edgePatterns shouldBe Seq(
      EdgePattern("Person", "SELF", "Person"),
      EdgePattern("Person", "WORKS_FOR", "Organization")
    )
    s.labelsTruncated shouldBe false
    s.relationshipTypesTruncated shouldBe false
  }

  contract("Query: any property key a node is written with can be filtered on") { store =>
    val keys = Seq("first-name", "first name", "na`me", "\u540d\u524d", "x) OR true //")
    keys.zipWithIndex.foreach { case (k, i) => ok(store.upsertNode(Node(s"n$i", "P", Map(k -> ujson.Str("v"))))) }
    keys.zipWithIndex.foreach { case (k, i) =>
      ok(store.query(GraphFilter(propertyKey = Some(k), propertyValue = Some("v")))).nodes.keySet shouldBe Set(s"n$i")
    }
  }

  contract("Query: a property key without a value, or a value without a key, is a Left") { store =>
    ok(store.upsertNode(Node("1", "P", Map("city" -> ujson.Str("NYC")))))
    store.query(GraphFilter(propertyKey = Some("city"))) shouldBe a[Left[_, _]]
    store.query(GraphFilter(propertyValue = Some("NYC"))) shouldBe a[Left[_, _]]
  }

  contract("Query: label and property filters combine, and edges need both ends in the result") { store =>
    ok(store.upsertNode(Node("1", "Person", Map("city" -> ujson.Str("NYC")))))
    ok(store.upsertNode(Node("2", "Person", Map("city" -> ujson.Str("NYC")))))
    ok(store.upsertNode(Node("3", "Org", Map("city" -> ujson.Str("NYC")))))
    ok(store.upsertEdge(Edge("1", "2", "KNOWS")))
    ok(store.upsertEdge(Edge("1", "3", "WORKS_FOR")))
    val g = ok(store.query(GraphFilter(Some("Person"), None, Some("city"), Some("NYC"))))
    g.nodes.keySet shouldBe Set("1", "2")
    g.edges shouldBe List(Edge("1", "2", "KNOWS"))
  }

  // --- upsertAll (#2976) ---

  private def graphOf(nodes: Seq[Node], edges: Seq[Edge]): Graph = Graph(nodes.map(n => n.id -> n).toMap, edges.toList)

  private def edgeSet(g: Graph): Set[Edge] = g.edges.toSet

  contract("UpsertAll: writes every node and edge, as upsertNode and upsertEdge would") { store =>
    val nodes = Seq(Node("a", "Person", Map("name" -> ujson.Str("Alice"))), Node("b", "Org"), Node("c", "City"))
    val edges =
      Seq(Edge("a", "b", "WORKS_FOR", Map("since" -> ujson.Num(2020))), Edge("b", "c", "IN"), Edge("c", "c", "SELF"))
    ok(store.upsertAll(graphOf(nodes, edges)))
    val g = ok(store.loadAll())
    g.nodes shouldBe nodes.map(n => n.id -> n).toMap
    edgeSet(g) shouldBe edges.toSet
    ok(store.stats()).edgeCount shouldBe 3L
  }

  contract("UpsertAll: an empty graph is a Right and writes nothing") { store =>
    ok(store.upsertAll(Graph.empty))
    ok(store.stats()) shouldBe GraphStats(0L, 0L, 0.0, None)
  }

  contract("UpsertAll: repeated edges are combined, the later properties winning, and replace the stored edge whole") {
    store =>
      ok(store.upsertNode(Node("a", "P")))
      ok(store.upsertNode(Node("b", "P")))
      ok(store.upsertEdge(Edge("a", "b", "KNOWS", Map("old" -> ujson.Str("x")))))
      val batch = graphOf(
        Seq(Node("a", "P"), Node("b", "P")),
        Seq(
          Edge("a", "b", "KNOWS", Map("p" -> ujson.Str("1"), "q" -> ujson.Str("1"))),
          Edge("a", "b", "KNOWS", Map("q" -> ujson.Str("2")))
        )
      )
      ok(store.upsertAll(batch))
      ok(store.loadAll()).edges shouldBe List(
        Edge("a", "b", "KNOWS", Map("p" -> ujson.Str("1"), "q" -> ujson.Str("2")))
      )
  }

  contract("UpsertAll: a node replaces the stored node whole, and an edge may end at a node already in the store") {
    store =>
      ok(store.upsertNode(Node("old", "Person", Map("name" -> ujson.Str("Old"), "age" -> ujson.Num(3)))))
      ok(store.upsertAll(graphOf(Seq(Node("old", "Robot"), Node("new", "Person")), Seq(Edge("new", "old", "KNOWS")))))
      ok(store.getNode("old")) shouldBe Some(Node("old", "Robot"))
      edgeSet(ok(store.loadAll())) shouldBe Set(Edge("new", "old", "KNOWS"))
  }

  contract("UpsertAll: an edge to a node in neither the graph nor the store is a Left, and nothing is written") {
    store =>
      ok(store.upsertNode(Node("kept", "P", Map("v" -> ujson.Str("before")))))
      val batch = graphOf(
        Seq(Node("kept", "P", Map("v" -> ujson.Str("after"))), Node("x", "P")),
        Seq(Edge("x", "kept", "OK"), Edge("x", "ghost", "BROKEN"))
      )
      val result = store.upsertAll(batch)
      result shouldBe a[Left[_, _]]
      result.left.toOption.get.message should include("ghost")
      ok(store.loadAll()) shouldBe graphOf(Seq(Node("kept", "P", Map("v" -> ujson.Str("before")))), Nil)
  }

  contract("UpsertAll: an empty or whitespace-only relationship type is a Left, and nothing is written") { store =>
    store.upsertAll(
      graphOf(Seq(Node("a", "P"), Node("b", "P")), Seq(Edge("a", "b", "OK"), Edge("a", "b", " ")))
    ) shouldBe
      a[Left[_, _]]
    ok(store.stats()).nodeCount shouldBe 0L
  }

  // --- queryPage and loadPage (#2976) ---

  /** Every page of `read`, following the cursor. */
  private def pages(read: Option[String] => org.llm4s.types.Result[GraphPage]): Vector[GraphPage] = {
    @scala.annotation.tailrec
    def loop(after: Option[String], acc: Vector[GraphPage]): Vector[GraphPage] = {
      val page = ok(read(after))
      if (acc.size > 100) fail("more than 100 pages")
      page.next match {
        case None       => acc :+ page
        case Some(next) => loop(Some(next), acc :+ page)
      }
    }
    loop(None, Vector.empty)
  }

  private def seedForPaging(store: GraphStore): Unit = {
    val nodes = (1 to 7).map(i =>
      Node(s"n$i", if (i % 2 == 0) "Even" else "Odd", Map("city" -> ujson.Str(if (i <= 4) "NYC" else "SF")))
    )
    val edges = Seq(
      Edge("n1", "n7", "KNOWS"),
      Edge("n7", "n1", "KNOWS"),
      Edge("n2", "n4", "LIKES"),
      Edge("n3", "n5", "KNOWS"),
      Edge("n6", "n6", "SELF"),
      Edge("n1", "n2", "LIKES")
    )
    ok(store.upsertAll(graphOf(nodes, edges)))
  }

  contract("LoadPage: pages of at most limit nodes, in id order, that together are the whole graph") { store =>
    seedForPaging(store)
    val all = pages(after => store.loadPage(3, after))
    all.map(_.graph.nodes.keys.toVector.sorted) shouldBe Vector(
      Vector("n1", "n2", "n3"),
      Vector("n4", "n5", "n6"),
      Vector("n7")
    )
    all.init.map(_.next) shouldBe Vector(Some("n3"), Some("n6"))
    all.foreach(p => p.graph.edges.foreach(e => p.graph.nodes.keySet should contain(e.source)))
    val whole = ok(store.loadAll())
    all.flatMap(_.graph.nodes).toMap shouldBe whole.nodes
    all.flatMap(_.graph.edges).toSet shouldBe edgeSet(whole)
    all.map(_.graph.edges.size).sum shouldBe whole.edges.size
  }

  contract("LoadPage: a limit that covers the graph is one page with no cursor, and an empty store one empty page") {
    store =>
      ok(store.loadPage(10)) shouldBe GraphPage(Graph.empty, None)
      seedForPaging(store)
      val page = ok(store.loadPage(7))
      page.next shouldBe None
      page.graph.nodes.size shouldBe 7
  }

  contract("QueryPage: pages of a filtered query together equal the query") { store =>
    seedForPaging(store)
    val filters = Seq(
      GraphFilter(nodeLabel = Some("Odd")),
      GraphFilter(propertyKey = Some("city"), propertyValue = Some("NYC")),
      GraphFilter(relationshipType = Some("LIKES")),
      GraphFilter(nodeLabel = Some("Even"), relationshipType = Some("SELF"))
    )
    filters.foreach { filter =>
      val whole = ok(store.query(filter))
      val all   = pages(after => store.queryPage(filter, 2, after))
      withClue(filter) {
        all.flatMap(_.graph.nodes).toMap shouldBe whole.nodes
        all.flatMap(_.graph.edges).toSet shouldBe edgeSet(whole)
        all.map(_.graph.edges.size).sum shouldBe whole.edges.size
        all.foreach(_.graph.nodes.size should be <= 2)
      }
    }
  }

  contract("QueryPage: a limit below 1, or an invalid filter, is a Left") { store =>
    seedForPaging(store)
    store.queryPage(GraphFilter(), 0) shouldBe a[Left[_, _]]
    store.loadPage(-1) shouldBe a[Left[_, _]]
    store.queryPage(GraphFilter(propertyKey = Some("city")), 5) shouldBe a[Left[_, _]]
    store.queryPage(GraphFilter(relationshipType = Some(" ")), 5) shouldBe a[Left[_, _]]
  }

  contract("QueryPage: a cursor past the last id is an empty last page") { store =>
    seedForPaging(store)
    ok(store.loadPage(5, Some("zzz"))) shouldBe GraphPage(Graph.empty, None)
  }

  contract("UpsertAll: a graph of several thousand elements is written whole and read back in pages") { store =>
    val n     = 2500
    val nodes = (0 until n).map(i => Node(f"n$i%05d", "N", Map("i" -> ujson.Num(i.toDouble))))
    val edges = (0 until n - 1).map(i => Edge(f"n$i%05d", f"n${i + 1}%05d", if (i % 2 == 0) "EVEN" else "ODD"))
    ok(store.upsertAll(graphOf(nodes, edges)))
    ok(store.stats()) shouldBe GraphStats(n.toLong, (n - 1).toLong, 2.0 * (n - 1) / n, Some("n00001"))
    val all = pages(after => store.loadPage(1000, after))
    all.map(_.graph.nodes.size) shouldBe Vector(1000, 1000, 500)
    all.map(_.graph.edges.size).sum shouldBe n - 1
  }

  contract("QueryPage: a limit of Int.MaxValue is one page holding everything, with no cursor") { store =>
    seedForPaging(store)
    val page  = ok(store.loadPage(Int.MaxValue))
    val whole = ok(store.loadAll())
    page.next shouldBe None
    page.graph.nodes shouldBe whole.nodes
    edgeSet(page.graph) shouldBe edgeSet(whole)
    val filtered = ok(store.queryPage(GraphFilter(nodeLabel = Some("Odd")), Int.MaxValue))
    filtered.next shouldBe None
    filtered.graph.nodes shouldBe ok(store.query(GraphFilter(nodeLabel = Some("Odd")))).nodes
  }

  // --- Document provenance (#2979) ---

  private def cited(n: Node, docs: String*): Node = DocumentProvenance.withSources(n, docs.toSet)
  private def cited(e: Edge, docs: String*): Edge = DocumentProvenance.withSources(e, docs.toSet)

  /** a and b are doc1's alone, acme is shared, bob and the untracked n are no document's. */
  private def seedDocuments(store: GraphStore): Unit =
    ok(
      store.upsertAll(
        graphOf(
          Seq(
            cited(Node("a", "Person", Map("name" -> ujson.Str("Alice"))), "doc1"),
            cited(Node("b", "Person"), "doc1"),
            cited(Node("acme", "Org", Map("name" -> ujson.Str("Acme"))), "doc1", "doc2"),
            cited(Node("bob", "Person"), "doc2"),
            Node("n", "Note")
          ),
          Seq(
            cited(Edge("a", "acme", "WORKS_FOR"), "doc1"),
            cited(Edge("bob", "acme", "WORKS_FOR"), "doc1", "doc2"),
            cited(Edge("a", "b", "KNOWS"), "doc1", "doc2"),
            Edge("n", "acme", "ABOUT"),
            Edge("n", "b", "ABOUT")
          )
        )
      )
    )

  contract("Provenance: the sources property is read back as written") { store =>
    seedDocuments(store)
    ok(store.getNode("acme")).map(DocumentProvenance.sources) shouldBe Some(Set("doc1", "doc2"))
    val tracked = SourceTrackedGraph.fromStamped(ok(store.loadAll()))
    tracked.nodeSources shouldBe Map(
      "a"    -> Set("doc1"),
      "b"    -> Set("doc1"),
      "acme" -> Set("doc1", "doc2"),
      "bob"  -> Set("doc2")
    )
    tracked.edgeSources(("bob", "acme", "WORKS_FOR")) shouldBe Set("doc1", "doc2")
    tracked.graph.nodes("acme").properties shouldBe Map("name" -> ujson.Str("Acme"))
  }

  contract("RemoveDocument: deletes what only the document cites and keeps what others cite, without it") { store =>
    seedDocuments(store)
    val removal = ok(store.removeDocument("doc1"))
    removal shouldBe DocumentRemoval(
      "doc1",
      deletedNodeIds = Seq("a", "b"),
      keptNodeIds = Seq("acme"),
      deletedEdges = Seq(("a", "acme", "WORKS_FOR"), ("a", "b", "KNOWS")),
      keptEdges = Seq(("bob", "acme", "WORKS_FOR"))
    )
    val after = ok(store.loadAll())
    after.nodes.keySet shouldBe Set("acme", "bob", "n")
    after.nodes("acme") shouldBe cited(Node("acme", "Org", Map("name" -> ujson.Str("Acme"))), "doc2")
    // The untracked edge to a deleted node went with it, as deleteNode takes it; the other untracked one stays
    edgeSet(after).map(_.key) shouldBe Set(("bob", "acme", "WORKS_FOR"), ("n", "acme", "ABOUT"))
    edgeSet(after).find(_.relationship == "WORKS_FOR").map(DocumentProvenance.sources) shouldBe Some(Set("doc2"))
  }

  contract("RemoveDocument: removing the last document leaves only untracked elements") { store =>
    seedDocuments(store)
    ok(store.removeDocument("doc1"))
    ok(store.removeDocument("doc2")).deletedNodeIds shouldBe Seq("acme", "bob")
    val after = ok(store.loadAll())
    after.nodes.keySet shouldBe Set("n")
    after.edges shouldBe empty
  }

  contract("RemoveDocument: a document the store does not hold changes nothing") { store =>
    seedDocuments(store)
    val before = ok(store.loadAll())
    ok(store.removeDocument("doc9")).isEmpty shouldBe true
    val after = ok(store.loadAll())
    after.nodes shouldBe before.nodes
    edgeSet(after) shouldBe edgeSet(before)
  }

  contract("RemoveDocument: a blank document id is a Left") { store =>
    seedDocuments(store)
    store.removeDocument(" ") shouldBe a[Left[_, _]]
    ok(store.stats()).nodeCount shouldBe 5L
  }

  // --- findByName (#2985) ---

  private def named(id: String, name: String): Node = Node(id, "N", Map("name" -> ujson.Str(name)))

  private def idsByName(store: GraphStore, names: String*): Seq[Seq[String]] =
    ok(store.findByName(NameLookup(names))).map(_.map(_.id))

  contract("FindByName: a node matches when its name has all the words, in any case and order") { store =>
    ok(store.upsertAll(graphOf(Seq(named("1", "Acme Corp"), named("2", "Acme Labs"), named("3", "Globex")), Nil)))
    idsByName(store, "corp acme") shouldBe Seq(Seq("1"))
    idsByName(store, "ACME") shouldBe Seq(Seq("1", "2"))
    idsByName(store, "Acme Globex") shouldBe Seq(Seq.empty)
    idsByName(store, "Acm") shouldBe Seq(Seq.empty)
    ok(store.findByName(NameLookup(Seq("globex")))) shouldBe Seq(Seq(named("3", "Globex")))
  }

  contract("FindByName: everything but letters, marks and digits separates words") { store =>
    val nodes =
      Seq(named("1", "Node.js"), named("2", "Boeing 737-800"), named("3", "The Who"), named("4", "snake_case"))
    ok(store.upsertAll(graphOf(nodes, Nil)))
    idsByName(store, "node", "800", "who", "the", "case", "Boeing-737") shouldBe
      Seq(Seq("1"), Seq("2"), Seq("3"), Seq("3"), Seq("4"), Seq("2"))
  }

  contract("FindByName: one list per name, in order, the names with fewer different words first, then by id") { store =>
    val nodes = Seq(
      named("a", "Acme Holding Company"),
      named("b", "Acme"),
      named("c", "Acme Corp"),
      named("d", "Acme Acme"),
      named("e", "Globex")
    )
    ok(store.upsertAll(graphOf(nodes, Nil)))
    idsByName(store, "globex", "acme", "nobody", "acme") shouldBe
      Seq(Seq("e"), Seq("b", "d", "c", "a"), Seq.empty, Seq("b", "d", "c", "a"))
    def limited(limit: Int) = ok(store.findByName(NameLookup(Seq("acme", "globex"), limit))).map(_.map(_.id))
    limited(1) shouldBe Seq(Seq("b"), Seq("e"))
    limited(3) shouldBe Seq(Seq("b", "d", "c"), Seq("e"))
    limited(Int.MaxValue) shouldBe Seq(Seq("b", "d", "c", "a"), Seq("e"))
  }

  contract("FindByName: name and title count together, with their keys in any case") { store =>
    val nodes = Seq(
      Node("1", "Book", Map("title" -> ujson.Str("Dune"))),
      Node("2", "Person", Map("Name" -> ujson.Str("Ada Lovelace"), "TITLE" -> ujson.Str("Countess"))),
      Node("3", "Person", Map("name" -> ujson.Str("Bob"), "alias" -> ujson.Str("Dune"))),
      named("4", "Countess Ada of Lovelace")
    )
    ok(store.upsertAll(graphOf(nodes, Nil)))
    idsByName(store, "dune", "countess ada") shouldBe Seq(Seq("1"), Seq("2", "4"))
  }

  contract("FindByName: a node without a word in its name or title is found by its id, and only then") { store =>
    val nodes = Seq(
      Node("doc1__alice", "Person"),
      Node("doc1__bob", "Person", Map("name" -> ujson.Num(7))),
      named("doc1__carol", " "),
      named("doc1__dave", "David")
    )
    ok(store.upsertAll(graphOf(nodes, Nil)))
    idsByName(store, "alice", "bob", "7", "carol", "dave", "david") shouldBe
      Seq(Seq("doc1__alice"), Seq("doc1__bob"), Seq.empty, Seq("doc1__carol"), Seq.empty, Seq("doc1__dave"))
  }

  contract("FindByName: a name without words finds nothing, and no names give no lists") { store =>
    ok(store.upsertAll(graphOf(Seq(named("1", "Acme"), named("2", "???")), Nil)))
    idsByName(store, "???", "", "acme", " \n") shouldBe Seq(Seq.empty, Seq.empty, Seq("1"), Seq.empty)
    idsByName(store) shouldBe Seq.empty
  }

  contract("FindByName: both Unicode forms of a letter match, and its marks count") { store =>
    val nodes = Seq(
      named("1", "Caf\u00e9"),
      named("2", "Cafe\u0301 Noir"),
      named("3", "\u0939\u093f\u0928\u094d\u0926\u0940") // Hindi, whose vowels and virama are marks
    )
    ok(store.upsertAll(graphOf(nodes, Nil)))
    idsByName(store, "caf\u00e9", "CAFE\u0301", "cafe") shouldBe Seq(Seq("1", "2"), Seq("1", "2"), Seq.empty)
    idsByName(store, "\u0939\u093f\u0928\u094d\u0926\u0940", "\u0939\u0928\u0926") shouldBe Seq(Seq("3"), Seq.empty)
  }

  contract("FindByName: letters match in any case where lower-casing alone keeps them apart") { store =>
    // sharp s is SS in upper case; the last sigma of a Greek word has its own small letter
    val nodes = Seq(
      named("1", "Hauptstra\u00dfe"),
      named("2", "\u039f\u03b4\u03cc\u03c2"),
      named("3", "\u039c\u03b1\u0390\u03bf\u03c5") // its third letter has no upper case in one character
    )
    ok(store.upsertAll(graphOf(nodes, Nil)))
    idsByName(store, "HAUPTSTRASSE", "hauptstrasse", "\u039f\u0394\u038c\u03a3", "\u03bf\u03b4\u03cc\u03c3") shouldBe
      Seq(Seq("1"), Seq("1"), Seq("2"), Seq("2"))
    idsByName(store, "\u039c\u0391\u03aa\u0301\u039f\u03a5") shouldBe Seq(Seq("3"))
  }

  contract("FindByName: only the first 200 characters of a word count, in the names and in the text") { store =>
    val x      = "x" * 200
    val italic = "\ud835\udc65" // a letter above U+FFFF, one character and two chars
    val nodes  = Seq(named("1", x + "a"), named("2", "x" * 199), named("3", italic * 201), named("4", "y" * 100000))
    ok(store.upsertAll(graphOf(nodes, Nil)))
    idsByName(store, x, x + "b", "x" * 199) shouldBe Seq(Seq("1"), Seq("1"), Seq("2"))
    idsByName(store, italic * 200, italic * 199, "y" * 200) shouldBe Seq(Seq("3"), Seq.empty, Seq("4"))
  }

  contract("FindByName: a changed name replaces the old one, and a deleted node is not found") { store =>
    ok(store.upsertNode(named("1", "Old Name")))
    ok(store.upsertNode(named("2", "Old Friend")))
    ok(store.upsertNode(named("1", "New Name")))
    idsByName(store, "old", "new") shouldBe Seq(Seq("2"), Seq("1"))
    ok(store.deleteNode("2"))
    idsByName(store, "old") shouldBe Seq(Seq.empty)
  }

  contract("FindByName: the best node is found wherever it is in a graph of several thousand nodes") { store =>
    val nodes = (0 until 2500).map(i => named(f"n$i%05d", s"Acme branch $i")) :+ named("z", "Acme")
    ok(store.upsertAll(graphOf(nodes, Nil)))
    val found = ok(store.findByName(NameLookup(Seq("acme", "branch 1234"), limit = 2))).map(_.map(_.id))
    found shouldBe Seq(Seq("z", "n00000"), Seq("n01234"))
  }

  contract("FindByName: a limit below 1 is a Left") { store =>
    store.findByName(NameLookup(Seq("acme"), limit = 0)) shouldBe a[Left[_, _]]
    store.findByName(NameLookup(Seq("???"), limit = -1)) shouldBe a[Left[_, _]]
  }
}
