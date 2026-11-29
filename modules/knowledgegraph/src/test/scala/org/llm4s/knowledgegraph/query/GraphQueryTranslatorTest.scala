package org.llm4s.knowledgegraph.query

import org.llm4s.types.ProviderModelTypes.ModelName
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import org.scalamock.scalatest.MockFactory
import org.llm4s.knowledgegraph.{ Edge, Graph, Node }
import org.llm4s.testutil.SmallStack
import org.llm4s.knowledgegraph.storage.{ Direction, GraphSchema, InMemoryGraphStore }
import org.llm4s.types.Result
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.{ AssistantMessage, Completion }
import org.llm4s.error.ProcessingError
import java.time.Instant

class GraphQueryTranslatorTest extends AnyFunSuite with Matchers with MockFactory {

  private def buildTestStore(): InMemoryGraphStore = {
    val store = new InMemoryGraphStore()
    store.upsertNode(Node("alice", "Person", Map("name" -> ujson.Str("Alice"))))
    store.upsertNode(Node("bob", "Person", Map("name" -> ujson.Str("Bob"))))
    store.upsertNode(Node("acme", "Organization", Map("name" -> ujson.Str("Acme Corp"))))
    store.upsertEdge(Edge("alice", "acme", "WORKS_FOR"))
    store.upsertEdge(Edge("alice", "bob", "KNOWS"))
    store
  }

  private def makeCompletion(content: String): Completion = Completion(
    id = "test-id",
    model = ModelName("test-model"),
    created = Instant.ofEpochSecond(1234567890L),
    message = AssistantMessage(Some(content), Nil),
    usage = None
  )

  test("translate should parse find_nodes response") {
    val llmClient  = mock[LLMClient]
    val store      = buildTestStore()
    val translator = new GraphQueryTranslator(llmClient, store)

    val jsonResponse = """{"type": "find_nodes", "label": "Person", "properties": {"name": "Alice"}}"""

    (llmClient.complete _)
      .expects(*, *)
      .returning(Right(makeCompletion(jsonResponse)))

    val result = translator.translate("Find Alice")

    result should be(a[Right[_, _]])
    result.toOption.get shouldBe a[GraphQuery.FindNodes]
    val query = result.toOption.get.asInstanceOf[GraphQuery.FindNodes]
    query.label shouldBe Some("Person")
    query.properties shouldBe Map("name" -> "Alice")
  }

  test("translate should parse find_neighbors response") {
    val llmClient  = mock[LLMClient]
    val store      = buildTestStore()
    val translator = new GraphQueryTranslator(llmClient, store)

    val jsonResponse = """{"type": "find_neighbors", "node_id": "alice", "direction": "outgoing", "max_depth": 2}"""

    (llmClient.complete _)
      .expects(*, *)
      .returning(Right(makeCompletion(jsonResponse)))

    val result = translator.translate("Who does Alice know?")

    result should be(a[Right[_, _]])
    result.toOption.get shouldBe a[GraphQuery.FindNeighbors]
    val query = result.toOption.get.asInstanceOf[GraphQuery.FindNeighbors]
    query.nodeId shouldBe "alice"
    query.direction shouldBe Direction.Outgoing
    query.maxDepth shouldBe 2
  }

  test("translate should parse find_path response") {
    val llmClient  = mock[LLMClient]
    val store      = buildTestStore()
    val translator = new GraphQueryTranslator(llmClient, store)

    val jsonResponse = """{"type": "find_path", "from_node_id": "alice", "to_node_id": "bob", "max_hops": 3}"""

    (llmClient.complete _)
      .expects(*, *)
      .returning(Right(makeCompletion(jsonResponse)))

    val result = translator.translate("How is Alice connected to Bob?")

    result should be(a[Right[_, _]])
    result.toOption.get shouldBe a[GraphQuery.FindPath]
    val query = result.toOption.get.asInstanceOf[GraphQuery.FindPath]
    query.fromNodeId shouldBe "alice"
    query.toNodeId shouldBe "bob"
    query.maxHops shouldBe 3
  }

  test("translate should parse describe_node response") {
    val llmClient  = mock[LLMClient]
    val store      = buildTestStore()
    val translator = new GraphQueryTranslator(llmClient, store)

    val jsonResponse = """{"type": "describe_node", "node_id": "alice", "include_neighbors": true}"""

    (llmClient.complete _)
      .expects(*, *)
      .returning(Right(makeCompletion(jsonResponse)))

    val result = translator.translate("Tell me about Alice")

    result should be(a[Right[_, _]])
    result.toOption.get shouldBe a[GraphQuery.DescribeNode]
    val query = result.toOption.get.asInstanceOf[GraphQuery.DescribeNode]
    query.nodeId shouldBe "alice"
    query.includeNeighbors shouldBe true
  }

  test("translate should parse composite response") {
    val llmClient  = mock[LLMClient]
    val store      = buildTestStore()
    val translator = new GraphQueryTranslator(llmClient, store)

    val jsonResponse =
      """
        |{
        |  "type": "composite",
        |  "steps": [
        |    {"type": "find_nodes", "label": "Person"},
        |    {"type": "find_neighbors", "node_id": "alice", "direction": "both"}
        |  ]
        |}
        |""".stripMargin

    (llmClient.complete _)
      .expects(*, *)
      .returning(Right(makeCompletion(jsonResponse)))

    val result = translator.translate("Get all people and Alice's connections")

    result should be(a[Right[_, _]])
    result.toOption.get shouldBe a[GraphQuery.CompositeQuery]
    val query = result.toOption.get.asInstanceOf[GraphQuery.CompositeQuery]
    query.steps should have size 2
  }

  test("translate should handle markdown-wrapped JSON") {
    val llmClient  = mock[LLMClient]
    val store      = buildTestStore()
    val translator = new GraphQueryTranslator(llmClient, store)

    val jsonResponse =
      """```json
        |{"type": "find_nodes", "label": "Person"}
        |```""".stripMargin

    (llmClient.complete _)
      .expects(*, *)
      .returning(Right(makeCompletion(jsonResponse)))

    val result = translator.translate("Find all people")

    result should be(a[Right[_, _]])
    result.toOption.get shouldBe a[GraphQuery.FindNodes]
  }

  test("translate should fail on invalid JSON") {
    val llmClient  = mock[LLMClient]
    val store      = buildTestStore()
    val translator = new GraphQueryTranslator(llmClient, store)

    (llmClient.complete _)
      .expects(*, *)
      .returning(Right(makeCompletion("not valid json {")))

    val result = translator.translate("test")

    result should be(a[Left[_, _]])
    result.left.toOption.get shouldBe a[ProcessingError]
  }

  test("translate should fail on unknown query type") {
    val llmClient  = mock[LLMClient]
    val store      = buildTestStore()
    val translator = new GraphQueryTranslator(llmClient, store)

    (llmClient.complete _)
      .expects(*, *)
      .returning(Right(makeCompletion("""{"type": "unknown_query"}""")))

    val result = translator.translate("test")

    result should be(a[Left[_, _]])
    result.left.toOption.get shouldBe a[ProcessingError]
  }

  test("translate should propagate LLM errors") {
    val llmClient  = mock[LLMClient]
    val store      = buildTestStore()
    val translator = new GraphQueryTranslator(llmClient, store)

    val error = ProcessingError("llm_error", "LLM request failed")
    (llmClient.complete _)
      .expects(*, *)
      .returning(Left(error))

    val result = translator.translate("test")

    result should be(a[Left[_, _]])
    result.left.toOption.get shouldBe error
  }

  test("buildSchemaContext should include node labels and relationship types") {
    val llmClient  = mock[LLMClient]
    val store      = buildTestStore()
    val translator = new GraphQueryTranslator(llmClient, store)

    val schemaResult = translator.buildSchemaContext()

    schemaResult should be(a[Right[_, _]])
    val schema = schemaResult.toOption.get
    schema should include("Person")
    schema should include("Organization")
    schema should include("WORKS_FOR")
    schema should include("KNOWS")
    schema should include("(Person)-[:WORKS_FOR]->(Organization)")
    schema should include("Person: properties=[name]")
  }

  test("buildSchemaContext reads GraphStore.schema, never the whole graph (#3336)") {
    val store = new InMemoryGraphStore() {
      override def loadAll(): Result[Graph] = Left(ProcessingError("test", "loadAll must not be called"))
      override def schema(maxEntries: Int): Result[GraphSchema] =
        Right(GraphSchema.empty.copy(nodeLabels = Seq("Person"), relationshipTypes = Seq("KNOWS")))
    }
    val schema = new GraphQueryTranslator(mock[LLMClient], store).buildSchemaContext().toOption.get
    schema should include("Node Labels: Person")
    schema should include("Relationship Types: KNOWS")
  }

  test("buildSchemaContext lists at most maxSchemaEntries labels and types and says it cut (#3336)") {
    val store = new InMemoryGraphStore()
    (0 until 5).foreach(i => store.upsertNode(Node(s"n$i", s"Label$i")))
    (0 until 4).foreach(i => store.upsertEdge(Edge(s"n$i", s"n${i + 1}", s"REL_$i")))
    val schema =
      new GraphQueryTranslator(mock[LLMClient], store, maxSchemaEntries = 2).buildSchemaContext().toOption.get
    schema should include("Node Labels: Label0, Label1 (truncated: the graph has more than 2)")
    schema should include("Relationship Types: REL_0, REL_1 (truncated: the graph has more than 2)")
    (schema should not).include("Label3") // Label2 appears only as the target of REL_1
    (schema should not).include("REL_2")
  }

  test("GraphQueryTranslator refuses maxSchemaEntries below 1") {
    an[IllegalArgumentException] should be thrownBy new GraphQueryTranslator(
      mock[LLMClient],
      new InMemoryGraphStore(),
      maxSchemaEntries = 0
    )
  }

  test("parseQueryResponse should handle find_neighbors without optional fields") {
    val llmClient  = mock[LLMClient]
    val store      = buildTestStore()
    val translator = new GraphQueryTranslator(llmClient, store)

    val result = translator.parseQueryResponse("""{"type": "find_neighbors", "node_id": "alice"}""")

    result should be(a[Right[_, _]])
    val query = result.toOption.get.asInstanceOf[GraphQuery.FindNeighbors]
    query.nodeId shouldBe "alice"
    query.direction shouldBe Direction.Both
    query.maxDepth shouldBe 1
    query.relationshipType shouldBe None
  }

  test("parseQueryResponse should fail when find_neighbors missing node_id") {
    val llmClient  = mock[LLMClient]
    val store      = buildTestStore()
    val translator = new GraphQueryTranslator(llmClient, store)

    val result = translator.parseQueryResponse("""{"type": "find_neighbors"}""")

    result should be(a[Left[_, _]])
  }

  test("parseQueryResponse should fail when find_path missing required fields") {
    val llmClient  = mock[LLMClient]
    val store      = buildTestStore()
    val translator = new GraphQueryTranslator(llmClient, store)

    val result = translator.parseQueryResponse("""{"type": "find_path", "from_node_id": "alice"}""")

    result should be(a[Left[_, _]])
  }

  // The reply is model output: nested too deeply it is a Left naming the limit, refused before it is
  // parsed into a value whose rendering (an error message, a log line) overflows the stack - a
  // StackOverflowError is not caught by `Try` and escaped the Result (#1562). On a 1 MB stack, so
  // the outcome is deterministic; it is reduced inside it so no deep value is rendered.
  test("parseQueryResponse returns a Left naming the limit, not a StackOverflowError, for a reply nested too deeply") {
    val llmClient  = mock[LLMClient]
    val translator = new GraphQueryTranslator(llmClient, buildTestStore())
    val deep       = "[" * 100000 + "]" * 100000

    SmallStack.run(translator.parseQueryResponse(deep).left.map(e => (e, e.message)).map(_ => "a query")) match {
      case Right(Left((e: ProcessingError, message))) =>
        e.operation shouldBe "query_parse"
        message should include("512")
      case Right(other) => fail(s"expected a ProcessingError, got ${other.fold(_.getClass.getName, identity)}")
      case Left(thrown) => fail(s"expected a Left, but parseQueryResponse threw $thrown")
    }
  }
}
