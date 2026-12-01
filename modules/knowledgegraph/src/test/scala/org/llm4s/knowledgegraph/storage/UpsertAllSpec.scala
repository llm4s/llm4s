package org.llm4s.knowledgegraph.storage

import org.llm4s.error.ProcessingError
import org.llm4s.knowledgegraph.{ Edge, Graph, Node }
import org.llm4s.types.Result
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import java.nio.file.{ Files, Path }
import scala.collection.mutable.ArrayBuffer

/**
 * `GraphStore.upsertAll` (#2976) beyond the contract: the in-memory and JSON stores end in exactly the state, edge
 * order included, that writing the graph one element at a time leaves, and the trait's default writes element by
 * element, nodes first, after checking the graph.
 */
class UpsertAllSpec extends AnyFunSuite with Matchers {

  private def ok[A](r: Result[A]): A = r.fold(e => fail(s"expected Right, got Left($e)"), identity)

  private val base = Graph(
    Map("a" -> Node("a", "P"), "b" -> Node("b", "P"), "c" -> Node("c", "P")),
    List(Edge("a", "b", "R1"), Edge("b", "c", "R1"), Edge("c", "a", "R1"), Edge("a", "c", "R2"))
  )
  // Re-upserts edges from the middle of the stored order, adds a node, and repeats one key within the batch
  private val batch = Graph(
    Map("d" -> Node("d", "Q"), "b" -> Node("b", "P2")),
    List(
      Edge("b", "c", "R1", Map("v" -> ujson.Num(1))),
      Edge("d", "a", "R3"),
      Edge("a", "b", "R1", Map("v" -> ujson.Num(2))),
      Edge("b", "c", "R1", Map("w" -> ujson.Num(3)))
    )
  )

  private def oneByOne(store: GraphStore, graph: Graph): Unit = {
    // The repeats of a whole graph are combined first (#2977), as upsertAll documents
    val distinct = Graph.empty.merge(graph)
    distinct.nodes.values.foreach(n => ok(store.upsertNode(n)))
    distinct.edges.foreach(e => ok(store.upsertEdge(e)))
  }

  private def withJsonPath[A](body: Path => A): A = {
    val dir = Files.createTempDirectory("llm4s-upsertall-")
    try body(dir.resolve("g.json"))
    finally {
      Files.list(dir).forEach(p => Files.deleteIfExists(p))
      Files.deleteIfExists(dir)
    }
  }

  test("InMemoryGraphStore: upsertAll leaves the graph, edge order included, that one-by-one upserts leave") {
    val single = new InMemoryGraphStore()
    oneByOne(single, base)
    oneByOne(single, batch)
    val batched = new InMemoryGraphStore()
    oneByOne(batched, base)
    batched.upsertAll(batch) shouldBe Right(())
    batched.snapshot() shouldBe single.snapshot()
  }

  test("JsonGraphStore: upsertAll leaves the file and graph, edge order included, that one-by-one upserts leave") {
    withJsonPath { p1 =>
      withJsonPath { p2 =>
        val single = new JsonGraphStore(p1)
        oneByOne(single, base)
        oneByOne(single, batch)
        val batched = new JsonGraphStore(p2)
        oneByOne(batched, base)
        batched.upsertAll(batch) shouldBe Right(())
        ok(batched.loadAll()) shouldBe ok(single.loadAll())
        ok(new JsonGraphStore(p2).loadAll()) shouldBe ok(new JsonGraphStore(p1).loadAll())
      }
    }
  }

  test("JsonGraphStore: a refused upsertAll leaves the file as it was") {
    withJsonPath { p =>
      val store = new JsonGraphStore(p)
      oneByOne(store, base)
      val before = Files.readAllBytes(p).toVector
      store.upsertAll(batch.copy(edges = batch.edges :+ Edge("d", "nowhere", "R"))) shouldBe a[Left[_, _]]
      Files.readAllBytes(p).toVector shouldBe before
      ok(store.loadAll()) shouldBe ok(new JsonGraphStore(p).loadAll())
    }
  }

  test("JsonGraphStore: upsertAll on a missing file creates it with the graph") {
    withJsonPath { p =>
      new JsonGraphStore(p).upsertAll(base) shouldBe Right(())
      ok(new JsonGraphStore(p).loadAll()) shouldBe base
    }
  }

  // ─── The trait's default, for a store that does not override it ─────────────────────────────────────────────────

  /** A store that keeps a log of the writes it is asked for, and refuses a node write for the ids in `failOn`. */
  final private class LoggingStore(failOn: Set[String] = Set.empty) extends GraphStore {
    val inner = new InMemoryGraphStore()
    val log   = ArrayBuffer.empty[String]
    def upsertNode(node: Node): Result[Unit] = {
      log += s"node ${node.id}"
      if (failOn(node.id)) Left(ProcessingError("test", s"refused ${node.id}")) else inner.upsertNode(node)
    }
    def upsertEdge(edge: Edge): Result[Unit] = {
      log += s"edge ${edge.source}-${edge.relationship}->${edge.target}"
      inner.upsertEdge(edge)
    }
    def getNode(id: String): Result[Option[Node]]                             = inner.getNode(id)
    def getNeighbors(nodeId: String, direction: Direction)                    = inner.getNeighbors(nodeId, direction)
    def query(filter: GraphFilter): Result[Graph]                             = inner.query(filter)
    def traverse(startId: String, config: TraversalConfig)                    = inner.traverse(startId, config)
    def deleteNode(id: String): Result[Unit]                                  = inner.deleteNode(id)
    def deleteEdge(source: String, target: String, rel: String): Result[Unit] = inner.deleteEdge(source, target, rel)
    def loadAll(): Result[Graph]                                              = inner.loadAll()
    def stats(): Result[GraphStats]                                           = inner.stats()
  }

  test("default upsertAll writes every node, then every edge once, in the graph's order, repeats combined") {
    val store = new LoggingStore()
    ok(store.upsertAll(base))
    store.log.clear()
    store.upsertAll(batch) shouldBe Right(())
    store.log.take(2).toSet shouldBe Set("node d", "node b")
    store.log.drop(2).toList shouldBe List("edge b-R1->c", "edge d-R3->a", "edge a-R1->b")
    ok(store.loadAll()).edges.find(_.key == ("b", "c", "R1")).map(_.properties) shouldBe
      Some(Map("v" -> ujson.Num(1), "w" -> ujson.Num(3)))
  }

  test("default upsertAll checks endpoints and relationship types before writing anything") {
    val store = new LoggingStore()
    ok(store.upsertAll(base))
    store.log.clear()
    store.upsertAll(batch.copy(edges = batch.edges :+ Edge("d", "nowhere", "R"))) shouldBe a[Left[_, _]]
    store.upsertAll(batch.copy(edges = batch.edges :+ Edge("d", "a", " "))) shouldBe a[Left[_, _]]
    store.log shouldBe empty
  }

  test("default upsertAll stops at the first failed write, and writes no edge after a node write failed (#2963)") {
    val store  = new LoggingStore(failOn = Set("d"))
    val result = store.upsertAll(Graph(Map("d" -> Node("d", "Q")), List(Edge("d", "d", "SELF"))))
    result shouldBe Left(ProcessingError("test", "refused d"))
    store.log.toList shouldBe List("node d")
  }
}
