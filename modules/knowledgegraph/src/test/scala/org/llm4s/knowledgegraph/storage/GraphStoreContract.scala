package org.llm4s.knowledgegraph.storage

import org.llm4s.knowledgegraph.{ Edge, Graph, Node }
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

  // ─── #2976: upsertAll writes a whole graph as repeated upsertNode / upsertEdge would, or nothing ─────────────────

  /** What a test compares: nodes by id, and edges as a set (Neo4j keeps no edge order). */
  private def contents(store: GraphStore): (Map[String, Node], Set[Edge]) = {
    val g = ok(store.loadAll())
    (g.nodes, g.edges.toSet)
  }

  private def writeOneByOne(store: GraphStore, graph: Graph): Unit = {
    graph.nodes.values.foreach(n => ok(store.upsertNode(n)))
    graph.edges.foreach(e => ok(store.upsertEdge(e)))
  }

  /** Two nodes and two edges already stored, then a batch that replaces one node, adds one, and upserts edges. */
  private val stored = Graph(
    Map("1" -> Node("1", "A", Map("x" -> ujson.Num(1))), "2" -> Node("2", "B")),
    List(Edge("1", "2", "KNOWS", Map("w" -> ujson.Num(1))), Edge("1", "2", "LIKES"))
  )
  private val batch = Graph(
    Map("1" -> Node("1", "A2", Map("y" -> ujson.Num(2))), "3" -> Node("3", "C")),
    List(Edge("1", "2", "KNOWS", Map("w" -> ujson.Num(2))), Edge("2", "3", "E"), Edge("3", "1", "E"))
  )

  contract("upsertAll: nodes and edges are replaced whole and added, as single upserts replace and add them") { store =>
    writeOneByOne(store, stored)
    store.upsertAll(batch) shouldBe Right(())
    contents(store) shouldBe (
      Map("1" -> Node("1", "A2", Map("y" -> ujson.Num(2))), "2" -> Node("2", "B"), "3" -> Node("3", "C")),
      Set(
        Edge("1", "2", "KNOWS", Map("w" -> ujson.Num(2))),
        Edge("1", "2", "LIKES"),
        Edge("2", "3", "E"),
        Edge("3", "1", "E")
      )
    )
    ok(store.stats()).edgeCount shouldBe 4L
  }

  contract("upsertAll: the same graph written one element at a time and then with upsertAll changes nothing") { store =>
    writeOneByOne(store, stored)
    writeOneByOne(store, batch)
    val before = contents(store)
    store.upsertAll(batch) shouldBe Right(())
    contents(store) shouldBe before
  }

  contract("upsertAll: is idempotent") { store =>
    store.upsertAll(stored) shouldBe Right(())
    store.upsertAll(batch) shouldBe Right(())
    val once = contents(store)
    store.upsertAll(batch) shouldBe Right(())
    contents(store) shouldBe once
    ok(store.stats()).edgeCount shouldBe 4L
  }

  contract("upsertAll: an empty graph is a Right and changes nothing") { store =>
    writeOneByOne(store, stored)
    val before = contents(store)
    store.upsertAll(Graph.empty) shouldBe Right(())
    contents(store) shouldBe before
  }

  contract("upsertAll: a repeated edge in the graph is one edge, combined as Graph.merge combines it (#2977)") {
    store =>
      ok(store.upsertNode(Node("1", "A")))
      ok(store.upsertNode(Node("2", "B")))
      ok(store.upsertEdge(Edge("1", "2", "K", Map("c" -> ujson.Num(3)))))
      // The bare constructor does not collapse repeats; upsertAll reads the graph as #2977 reads a whole graph, then
      // replaces the stored edge whole, as upsertEdge does: the stored "c" is gone
      val repeated = Graph(
        Map.empty,
        List(
          Edge("1", "2", "K", Map("a" -> ujson.Num(1), "b" -> ujson.Num(1))),
          Edge("1", "2", "K", Map("b" -> ujson.Num(2)))
        )
      )
      store.upsertAll(repeated) shouldBe Right(())
      ok(store.loadAll()).edges shouldBe List(Edge("1", "2", "K", Map("a" -> ujson.Num(1), "b" -> ujson.Num(2))))
      ok(store.stats()).edgeCount shouldBe 1L
  }

  contract("upsertAll: an edge may end at a node already stored, not in the graph") { store =>
    ok(store.upsertNode(Node("old", "A")))
    store.upsertAll(Graph(Map("new" -> Node("new", "B")), List(Edge("new", "old", "R")))) shouldBe Right(())
    contents(store)._2 shouldBe Set(Edge("new", "old", "R"))
  }

  contract("upsertAll: an edge to a node neither stored nor in the graph is a Left, and nothing is written") { store =>
    writeOneByOne(store, stored)
    val before  = contents(store)
    val invalid = batch.copy(edges = batch.edges :+ Edge("3", "missing", "E"))
    store.upsertAll(invalid) shouldBe a[Left[_, _]]
    contents(store) shouldBe before
    ok(store.getNode("3")) shouldBe None
  }

  contract("upsertAll: an empty or whitespace-only relationship type is a Left, and nothing is written") { store =>
    writeOneByOne(store, stored)
    val before = contents(store)
    blankTypes.foreach { t =>
      store.upsertAll(batch.copy(edges = Edge("1", "3", t) :: batch.edges)) shouldBe a[Left[_, _]]
      store.upsertAll(batch.copy(edges = batch.edges :+ Edge("1", "3", t))) shouldBe a[Left[_, _]]
    }
    contents(store) shouldBe before
  }

  contract("upsertAll: a large graph is written whole, and reads back by neighbours, query and stats") { store =>
    val n     = 2500
    val nodes = (0 until n).map(i => s"n$i" -> Node(s"n$i", if (i % 2 == 0) "Even" else "Odd")).toMap
    val edges = (0 until n).toList.flatMap { i =>
      List(Edge(s"n$i", s"n${(i + 1) % n}", "NEXT"), Edge(s"n$i", s"n${(i * 7) % n}", "JUMP", Map("i" -> ujson.Num(i))))
    }
    store.upsertAll(Graph(nodes, edges)) shouldBe Right(())
    val stats = ok(store.stats())
    stats.nodeCount shouldBe n.toLong
    stats.edgeCount shouldBe (2L * n)
    ok(store.getNeighbors("n10", Direction.Outgoing)).map(_.edge).toSet shouldBe
      Set(Edge("n10", "n11", "NEXT"), Edge("n10", "n70", "JUMP", Map("i" -> ujson.Num(10))))
    ok(store.query(GraphFilter(nodeLabel = Some("Even")))).nodes should have size (n / 2).toLong
    contents(store)._2 shouldBe edges.toSet
  }
}
