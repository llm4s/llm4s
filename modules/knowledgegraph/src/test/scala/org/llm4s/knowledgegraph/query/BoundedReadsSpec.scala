package org.llm4s.knowledgegraph.query

import org.llm4s.error.ProcessingError
import org.llm4s.knowledgegraph.{ Edge, Graph, Node }
import org.llm4s.knowledgegraph.storage._
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.{ AssistantMessage, Completion }
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.scalamock.scalatest.MockFactory
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import java.time.Instant

/** The query layer answers without reading the whole graph (#2976). */
class BoundedReadsSpec extends AnyFunSuite with Matchers with MockFactory {

  /** Delegates to an in-memory store, but refuses `loadAll` and an unfiltered `query`. */
  private class NoWholeGraph(underlying: InMemoryGraphStore) extends GraphStore {
    private val refused                                    = Left(ProcessingError("test", "the whole graph was read"))
    override def upsertNode(node: Node): Result[Unit]      = underlying.upsertNode(node)
    override def upsertEdge(edge: Edge): Result[Unit]      = underlying.upsertEdge(edge)
    override def getNode(id: String): Result[Option[Node]] = underlying.getNode(id)
    override def getNeighbors(nodeId: String, direction: Direction): Result[Seq[EdgeNodePair]] =
      underlying.getNeighbors(nodeId, direction)
    override def query(filter: GraphFilter): Result[Graph] =
      if (filter == GraphFilter()) refused else underlying.query(filter)
    override def queryPage(filter: GraphFilter, limit: Int, after: Option[String]): Result[GraphPage] =
      underlying.queryPage(filter, limit, after)
    override def traverse(startId: String, config: TraversalConfig): Result[Seq[Node]] =
      underlying.traverse(startId, config)
    override def deleteNode(id: String): Result[Unit] = underlying.deleteNode(id)
    override def deleteEdge(source: String, target: String, relationship: String): Result[Unit] =
      underlying.deleteEdge(source, target, relationship)
    override def loadAll(): Result[Graph]                     = refused
    override def stats(): Result[GraphStats]                  = underlying.stats()
    override def schema(maxEntries: Int): Result[GraphSchema] = underlying.schema(maxEntries)
  }

  private def chain(n: Int): InMemoryGraphStore = {
    val nodes = (0 to n).map(i => Node(f"n$i%04d", "N", Map("name" -> ujson.Str(s"Node $i"))))
    val edges = (0 until n).map(i => Edge(f"n$i%04d", f"n${i + 1}%04d", "NEXT"))
    InMemoryGraphStore.fromGraph(Graph(nodes.map(x => x.id -> x).toMap, edges.toList)).toOption.get
  }

  test("FindPath reads the neighbourhood, not the whole graph, and finds the shortest path") {
    val store  = new NoWholeGraph(chain(50))
    val result = new GraphQueryExecutor(store).execute(GraphQuery.FindPath("n0000", "n0003", maxHops = 5))
    val qr     = result.toOption.get
    qr.paths shouldBe Seq(
      List(Edge("n0000", "n0001", "NEXT"), Edge("n0001", "n0002", "NEXT"), Edge("n0002", "n0003", "NEXT"))
    )
  }

  test("FindPath with Direction.Both and Incoming, and none within the hop limit") {
    val store = new NoWholeGraph(chain(10))
    val exec  = new GraphQueryExecutor(store)
    exec
      .execute(GraphQuery.FindPath("n0003", "n0001", maxHops = 3, direction = Direction.Incoming))
      .toOption
      .get
      .paths
      .map(_.size) shouldBe Seq(2)
    exec
      .execute(GraphQuery.FindPath("n0003", "n0001", maxHops = 3, direction = Direction.Both))
      .toOption
      .get
      .paths
      .map(_.size) shouldBe Seq(2)
    exec.execute(GraphQuery.FindPath("n0000", "n0009", maxHops = 3)).toOption.get.paths shouldBe empty
  }

  test("entity resolution pages through the nodes rather than loading the graph") {
    val llm   = mock[LLMClient]
    val inner = chain(GraphQAPipeline.EntityScanPageSize + 200)
    val last  = f"n${GraphQAPipeline.EntityScanPageSize + 150}%04d"
    val reply = s"""[{"mention": "Node ${GraphQAPipeline.EntityScanPageSize + 150}", "label": "N"}]"""
    (llm.complete _)
      .expects(*, *)
      .returning(
        Right(
          Completion(
            id = "id",
            created = Instant.EPOCH,
            model = ModelName("m"),
            message = AssistantMessage(Some(reply), Nil)
          )
        )
      )
    val pipeline = new GraphQAPipeline(llm, new NoWholeGraph(inner), GraphQAConfig(useRanking = false))
    pipeline.identifyEntities("Who?").toOption.get.map(e => e.nodeId -> e.confidence) shouldBe Seq(last -> 1.0)
  }

  test("entity resolution over tens of thousands of pages does not overflow the stack") {
    val llm   = mock[LLMClient]
    val n     = 20000
    val nodes = (0 until n).map(i => Node(f"n$i%05d", "N", Map("name" -> ujson.Str(s"Node $i"))))
    val inner = InMemoryGraphStore.fromGraph(Graph(nodes.map(x => x.id -> x).toMap, Nil)).toOption.get
    // Every page holds one node, whatever limit is asked for
    val onePerPage = new NoWholeGraph(inner) {
      override def queryPage(filter: GraphFilter, limit: Int, after: Option[String]): Result[GraphPage] =
        inner.queryPage(filter, 1, after)
    }
    val reply = """[{"mention": "Node 19999", "label": "N"}]"""
    (llm.complete _)
      .expects(*, *)
      .returning(
        Right(
          Completion(
            id = "id",
            created = Instant.EPOCH,
            model = ModelName("m"),
            message = AssistantMessage(Some(reply), Nil)
          )
        )
      )
    val pipeline = new GraphQAPipeline(llm, onePerPage, GraphQAConfig(useRanking = false))
    pipeline.identifyEntities("Who?").toOption.get.map(_.nodeId) shouldBe Seq("n19999")
  }

  test("FindPath along a 10,000-node chain does not overflow the stack") {
    val n     = 10000
    val store = new NoWholeGraph(chain(n - 1))
    val exec  = new GraphQueryExecutor(store, maxDepth = n)
    val qr = exec.execute(GraphQuery.FindPath("n0000", f"n${n - 1}%04d", maxHops = n, direction = Direction.Outgoing))
    qr.toOption.get.paths.map(_.size) shouldBe Seq(n - 1)
  }
}
