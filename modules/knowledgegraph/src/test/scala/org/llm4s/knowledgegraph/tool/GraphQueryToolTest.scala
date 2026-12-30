package org.llm4s.knowledgegraph.tool

import org.llm4s.types.ProviderModelTypes.ModelName
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import org.scalamock.scalatest.MockFactory
import org.llm4s.knowledgegraph.{ Edge, Node }
import org.llm4s.knowledgegraph.query.GraphQAConfig
import org.llm4s.knowledgegraph.storage.InMemoryGraphStore
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.{ AssistantMessage, Completion }
import org.llm4s.toolapi.{ ToolCallError, ToolCallRequest, ToolRegistry }
import java.time.Instant

class GraphQueryToolTest extends AnyFunSuite with Matchers with MockFactory {

  private def buildTestStore(): InMemoryGraphStore = {
    val store = new InMemoryGraphStore()
    store.upsertNode(Node("alice", "Person", Map("name" -> ujson.Str("Alice"), "role" -> ujson.Str("Engineer"))))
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

  test("toolSafe should create a valid tool") {
    val llmClient = mock[LLMClient]
    val store     = buildTestStore()

    val result = GraphQueryTool.toolSafe(llmClient, store)

    result should be(a[Right[_, _]])
    val tool = result.toOption.get
    tool.name shouldBe "graph_query"
    tool.description should include("knowledge graph")
  }

  test("tool should be registrable in ToolRegistry") {
    val llmClient = mock[LLMClient]
    val store     = buildTestStore()

    val tool = GraphQueryTool.toolSafe(llmClient, store)
    tool should be(a[Right[_, _]])

    val registry = ToolRegistry.of(Seq(tool.toOption.get)).toOption.get
    registry.tool("graph_query") should be(defined)
  }

  test("tool should execute via ToolRegistry with question parameter") {
    val llmClient = mock[LLMClient]
    val store     = buildTestStore()
    val config    = GraphQAConfig(useRanking = false)

    // Entity identification response
    val entityResponse = """[{"mention": "Alice", "label": "Person"}]"""
    // Query translation response
    val queryResponse = """{"type": "describe_node", "node_id": "alice", "include_neighbors": true}"""
    // Answer generation response
    val answerResponse = "Alice is an Engineer at Acme Corp."

    (llmClient.complete _)
      .expects(*, *)
      .returning(Right(makeCompletion(entityResponse)))
      .once()

    (llmClient.complete _)
      .expects(*, *)
      .returning(Right(makeCompletion(queryResponse)))
      .once()

    (llmClient.complete _)
      .expects(*, *)
      .returning(Right(makeCompletion(answerResponse)))
      .once()

    val tool     = GraphQueryTool.toolSafe(llmClient, store, config).toOption.get
    val registry = ToolRegistry.of(Seq(tool)).toOption.get

    val args   = ujson.Obj("question" -> ujson.Str("Tell me about Alice"))
    val result = registry.execute(ToolCallRequest("graph_query", args))

    result should be(a[Right[_, _]])
    val json = result.toOption.get
    json("answer").str should include("Alice")
    json("entityCount").num.toInt should be >= 0
  }

  test("tool schema should include question as required parameter") {
    val llmClient = mock[LLMClient]
    val store     = buildTestStore()

    val tool   = GraphQueryTool.toolSafe(llmClient, store).toOption.get
    val schema = tool.toolDefinition(strict = true)

    val functionSchema = schema("function")
    functionSchema("name").str shouldBe "graph_query"

    val params   = functionSchema("parameters")
    val required = params("required").arr.map(_.str)
    required should contain("question")
  }

  test("GraphQueryToolResult should serialize to JSON correctly") {
    val result = GraphQueryToolResult(
      answer = "Test answer",
      citations = Seq("[Person] alice (name: Alice)"),
      entityCount = 1
    )

    val json = upickle.default.writeJs(result)
    json("answer").str shouldBe "Test answer"
    json("citations").arr should have size 1
    json("entityCount").num.toInt shouldBe 1
  }

  test("an answer cut at maxAnswerChars never splits a surrogate pair (#3909)") {
    val answer = "a" * 9 + "\uD83D\uDE00" + "rest" // the emoji's two units straddle the 10th character
    val llm = new org.llm4s.knowledgegraph.query.ScriptedLLM(
      """[{"mention": "Alice", "label": "Person"}]""",
      """{"type": "describe_node", "node_id": "alice", "include_neighbors": true}""",
      answer
    )
    val tool = GraphQueryTool.toolSafe(llm, buildTestStore(), GraphQAConfig(useRanking = false), maxAnswerChars = 10)
    val json = ToolRegistry
      .of(Seq(tool.toOption.get))
      .toOption
      .get
      .execute(ToolCallRequest("graph_query", ujson.Obj("question" -> ujson.Str("Tell me about Alice"))))
      .toOption
      .get
    json("answer").str shouldBe "a" * 9 + "... [6 more chars]"
  }

  private def buildChainStore(): InMemoryGraphStore = {
    val store = new InMemoryGraphStore()
    store.upsertNode(Node("alice", "Person", Map("name" -> ujson.Str("Alice"))))
    store.upsertNode(Node("bob", "Person", Map("name" -> ujson.Str("Bob"))))
    store.upsertNode(Node("carol", "Person", Map("name" -> ujson.Str("Carol"))))
    store.upsertNode(Node("dave", "Person", Map("name" -> ujson.Str("Dave"))))
    store.upsertEdge(Edge("alice", "bob", "KNOWS"))
    store.upsertEdge(Edge("bob", "carol", "KNOWS"))
    store.upsertEdge(Edge("carol", "dave", "KNOWS"))
    store
  }

  private def executeWithChain(config: GraphQAConfig, args: ujson.Obj): ujson.Value = {
    val llm = new org.llm4s.knowledgegraph.query.ScriptedLLM(
      """[{"mention": "Alice", "label": "Person"}]""",
      """{"type": "describe_node", "node_id": "alice", "include_neighbors": false}""",
      "Alice has connections."
    )
    val tool     = GraphQueryTool.toolSafe(llm, buildChainStore(), config).toOption.get
    val registry = ToolRegistry.of(Seq(tool)).toOption.get
    registry.execute(ToolCallRequest("graph_query", args)) match {
      case Right(json) => json
      case Left(err)   => fail(s"Expected Right, got $err")
    }
  }

  test("tool fails with max_hops error and makes no model call when max_hops has wrong type") {
    val llmClient = mock[LLMClient]
    val store     = buildTestStore()
    val tool      = GraphQueryTool.toolSafe(llmClient, store).toOption.get
    val registry  = ToolRegistry.of(Seq(tool)).toOption.get

    Seq(ujson.Str("two"), ujson.Num(2.5), ujson.Str("2")).foreach { badMaxHops =>
      val args = ujson.Obj("question" -> ujson.Str("Who does Alice know?"), "max_hops" -> badMaxHops)
      val res  = registry.execute(ToolCallRequest("graph_query", args))
      res match {
        case Left(err: ToolCallError.InvalidArguments) =>
          err.parameterErrors.map(_.parameterName) should contain("max_hops")
          err.message should include("max_hops")
        case other =>
          fail(s"Expected InvalidArguments for max_hops=$badMaxHops, got $other")
      }
    }
  }

  test("tool clamps max_hops to config.maxQueryDepth when executing via ToolRegistry") {
    val config = GraphQAConfig(useRanking = false).withMaxHops(1).withMaxQueryDepth(2)
    val json = executeWithChain(
      config,
      ujson.Obj("question" -> ujson.Str("Who does Alice know?"), "max_hops" -> ujson.Num(100))
    )
    val citations = json("citations").arr.map(_.str)
    citations.exists(_.contains("carol")) shouldBe true
    citations.exists(_.contains("dave")) shouldBe false
  }

  test("tool uses config.maxHops when max_hops is absent") {
    val config    = GraphQAConfig(useRanking = false).withMaxHops(1).withMaxQueryDepth(3)
    val json      = executeWithChain(config, ujson.Obj("question" -> ujson.Str("Who does Alice know?")))
    val citations = json("citations").arr.map(_.str)
    citations.exists(_.contains("bob")) shouldBe true
    citations.exists(_.contains("carol")) shouldBe false
  }

  test("tool schema max_hops description reflects configured maxHops default") {
    val llmClient = mock[LLMClient]
    val store     = buildTestStore()
    val config    = GraphQAConfig().withMaxHops(1)

    val tool   = GraphQueryTool.toolSafe(llmClient, store, config).toOption.get
    val schema = tool.toolDefinition(strict = true)
    val desc   = schema("function")("parameters")("properties")("max_hops")("description").str

    desc should include("default: 1")
  }
}
