package org.llm4s.knowledgegraph.extraction

import ch.qos.logback.classic.{ Level, Logger => LogbackLogger }
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.llm4s.error.ProcessingError
import org.llm4s.knowledgegraph.{ Edge, Graph, Node }
import org.llm4s.testutil.EchoedCredentials
import org.llm4s.types.Result
import org.scalatest.LoneElement
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import org.slf4j.LoggerFactory

import scala.jdk.CollectionConverters.*

/**
 * `GraphJsonParser` turns the JSON an LLM returns into a [[Graph]]. Both the generator and the
 * schema-guided extractor depend on it, so these tests pin the contract at its boundary: what a
 * valid document becomes, which wrapping it tolerates, and which `Left` each kind of bad input
 * gives.
 *
 * Messages are asserted by a stable fragment only (the field or phase they name), never by their
 * full wording.
 */
class GraphJsonParserSpec extends AnyFunSuite with Matchers with LoneElement {

  private val ErrorCode = "test_extraction"

  private def parse(input: String): Result[Graph] = GraphJsonParser.parse(input, ErrorCode)

  private val validJson: String =
    """{
      |  "nodes": [
      |    {"id": "alice", "label": "Person",
      |     "properties": {"name": "Alice", "age": 30, "active": true, "tags": ["a", "b"], "boss": null}},
      |    {"id": "acme", "label": "Organization"}
      |  ],
      |  "edges": [
      |    {"source": "alice", "target": "acme", "relationship": "WORKS_FOR", "properties": {"since": 2020}},
      |    {"source": "acme", "target": "alice", "relationship": "EMPLOYS"}
      |  ]
      |}""".stripMargin

  private def parsed(input: String): Graph = parse(input) match {
    case Right(graph) => graph
    case Left(error)  => fail(s"expected a graph, got: ${error.formatted}")
  }

  private def processingError(input: String): ProcessingError = parse(input) match {
    case Left(e: ProcessingError) => e
    case Left(other)              => fail(s"expected a ProcessingError, got: ${other.formatted}")
    case Right(graph)             => fail(s"expected a Left, got: $graph")
  }

  // ---------------------------------------------------------------------------
  // A valid document
  // ---------------------------------------------------------------------------

  test("a valid document gives nodes keyed by id and the edges in document order") {
    val graph = parsed(validJson)

    graph.nodes.keySet shouldBe Set("alice", "acme")
    graph.nodes("alice").label shouldBe "Person"
    graph.nodes("acme").label shouldBe "Organization"
    graph.edges.map(e => (e.source, e.target, e.relationship)) shouldBe
      List(("alice", "acme", "WORKS_FOR"), ("acme", "alice", "EMPLOYS"))
  }

  test("properties keep their JSON types") {
    val props = parsed(validJson).nodes("alice").properties

    props("name") shouldBe ujson.Str("Alice")
    props("age") shouldBe ujson.Num(30)
    props("active") shouldBe ujson.Bool(true)
    props("tags") shouldBe ujson.Arr("a", "b")
    props("boss") shouldBe ujson.Null
    parsed(validJson).edges.head.properties shouldBe Map("since" -> ujson.Num(2020))
  }

  test("a node or edge without properties gets an empty map") {
    val graph = parsed(validJson)

    graph.nodes("acme").properties shouldBe empty
    graph.edges(1).properties shouldBe empty
  }

  test("an empty properties object is an empty map") {
    val graph = parsed(
      """{"nodes": [{"id": "a", "label": "X", "properties": {}}], "edges": []}"""
    )

    graph.nodes("a").properties shouldBe empty
  }

  test("keys the parser does not know are ignored") {
    val graph = parsed(
      """{"version": 2,
        | "nodes": [{"id": "a", "label": "X", "confidence": 0.9}],
        | "edges": [{"source": "a", "target": "a", "relationship": "SELF", "weight": 3}]}""".stripMargin
    )

    graph.nodes("a") shouldBe Node("a", "X")
    graph.edges shouldBe List(Edge("a", "a", "SELF"))
  }

  test("an empty document gives an empty graph") {
    parse("""{"nodes": [], "edges": []}""") shouldBe Right(Graph(Map.empty, Nil))
  }

  test("ids, labels and properties may be non-ASCII") {
    val graph = parsed(
      """{"nodes": [{"id": "東京", "label": "都市", "properties": {"name": "Zürich 🚀"}}], "edges": []}"""
    )

    graph.nodes("東京").label shouldBe "都市"
    graph.nodes("東京").properties("name") shouldBe ujson.Str("Zürich 🚀")
  }

  test("a large document keeps every node and edge") {
    val n     = 2000
    val nodes = (0 until n).map(i => s"""{"id": "n$i", "label": "L"}""").mkString(",")
    val edges =
      (0 until n - 1).map(i => s"""{"source": "n$i", "target": "n${i + 1}", "relationship": "NEXT"}""").mkString(",")

    val graph = parsed(s"""{"nodes": [$nodes], "edges": [$edges]}""")

    graph.nodes.size shouldBe n
    graph.edges.size shouldBe n - 1
    graph.edges.last shouldBe Edge(s"n${n - 2}", s"n${n - 1}", "NEXT")
  }

  // ---------------------------------------------------------------------------
  // Wrapping the model puts around the JSON
  // ---------------------------------------------------------------------------

  test("a json code fence, a plain code fence and surrounding whitespace parse to the same graph") {
    val expected = parsed(validJson)

    parsed(s"```json\n$validJson\n```") shouldBe expected
    parsed(s"```\n$validJson\n```") shouldBe expected
    parsed(s"\n  \t$validJson \n\n") shouldBe expected
    parsed(s"  ```json\n$validJson\n```  \n") shouldBe expected
  }

  test("backticks inside a value are left alone") {
    val graph = parsed(
      """{"nodes": [{"id": "a", "label": "uses ``` fences"}], "edges": []}"""
    )

    graph.nodes("a").label shouldBe "uses ``` fences"
  }

  // ---------------------------------------------------------------------------
  // Input that is not a graph document
  // ---------------------------------------------------------------------------

  test("text that is not JSON is a ProcessingError carrying the error code") {
    List("this is not json", "", "   ", """{"nodes": [""", "```json\n```").foreach { input =>
      withClue(s"input: ${input.take(20)}") {
        processingError(input).operation shouldBe ErrorCode
      }
    }
  }

  private def tolerant(input: String): ParsedGraph = GraphJsonParser.parseTolerant(input, ErrorCode) match {
    case Right(p)    => p
    case Left(error) => fail(s"expected a graph, got: ${error.formatted}")
  }

  test("a missing or null nodes or edges is an empty list (#2978)") {
    List("""{"edges": []}""", """{"nodes": []}""", """{"nodes": null, "edges": null}""").foreach { input =>
      withClue(s"input: $input")(parsed(input) shouldBe Graph(Map.empty, Nil))
    }
    parsed("""{"nodes": [{"id": "a", "label": "X"}]}""").nodes.keySet shouldBe Set("a")
  }

  test("nodes or edges that are neither an array nor null, or an object with neither, make the reply malformed") {
    processingError("{}").message should (include("nodes").and(include("edges")))
    processingError("""{"api_key": "x"}""").operation shouldBe ErrorCode
    List("""{"nodes": {"id": "a"}, "edges": []}""", """{"nodes": [], "edges": "none"}""").foreach { input =>
      withClue(input) {
        val error = processingError(input)
        error.operation shouldBe ErrorCode
        error.message should include("Failed to extract graph structure")
      }
    }
  }

  test("an element missing a required field, or not an object, is dropped and reported; the rest is kept (#2978)") {
    val dropped = List(
      "node without id"       -> """{"nodes": [{"label": "X"}, {"id": "k", "label": "K"}], "edges": []}""",
      "node without label"    -> """{"nodes": [{"id": "a"}, {"id": "k", "label": "K"}], "edges": []}""",
      "numeric label"         -> """{"nodes": [{"id": "a", "label": 5}, {"id": "k", "label": "K"}], "edges": []}""",
      "node is not an object" -> """{"nodes": ["a", null, {"id": "k", "label": "K"}], "edges": []}""",
      "id null"               -> """{"nodes": [{"id": null, "label": "X"}, {"id": "k", "label": "K"}], "edges": []}""",
      "edge without source" -> """{"nodes": [{"id": "k", "label": "K"}], "edges": [{"target": "k", "relationship": "R"}]}""",
      "edge without target" -> """{"nodes": [{"id": "k", "label": "K"}], "edges": [{"source": "k", "relationship": "R"}]}""",
      "edge without relationship" -> """{"nodes": [{"id": "k", "label": "K"}], "edges": [{"source": "k", "target": "k"}]}""",
      "edge is not an object" -> """{"nodes": [{"id": "k", "label": "K"}], "edges": [null, 3]}"""
    )
    dropped.foreach { case (name, input) =>
      withClue(name) {
        val result = tolerant(input)
        result.graph.nodes.keySet shouldBe Set("k")
        result.graph.edges shouldBe empty
        result.dropped should not be empty
      }
    }
  }

  test("numeric ids, sources and targets are read as their text (#2978)") {
    val graph = parsed(
      """{"nodes": [{"id": 1, "label": "X"}, {"id": 2.0, "label": "Y"}],
        | "edges": [{"source": 1, "target": 2, "relationship": "R"}]}""".stripMargin
    )
    graph.nodes.keySet shouldBe Set("1", "2")
    graph.edges shouldBe List(Edge("1", "2", "R"))
  }

  test("null properties are empty, and properties that are not an object are dropped with a report (#2978)") {
    val result = tolerant(
      """{"nodes": [{"id": "a", "label": "X", "properties": null}, {"id": "b", "label": "X", "properties": [1]}],
        | "edges": [{"source": "a", "target": "b", "relationship": "R", "properties": "x"}]}""".stripMargin
    )
    result.graph.nodes.values.map(_.properties).toSet shouldBe Set(Map.empty)
    result.graph.edges shouldBe List(Edge("a", "b", "R"))
    result.dropped should have size 2
  }

  test("the JSON object is found inside prose, and a fence (#2978)") {
    val reply = s"Here is the graph you asked for:\n```json\n$validJson\n```\nLet me know if you need more."
    parsed(reply) shouldBe parsed(validJson)
    parsed(s"Sure! $validJson Hope that helps.") shouldBe parsed(validJson)
  }

  test("an edge to a node that is not defined is dropped and reported, the rest kept (#2978)") {
    val inputs = List(
      "missing target" -> """{"nodes": [{"id": "a", "label": "X"}], "edges": [{"source": "a", "target": "ghost", "relationship": "R"}, {"source": "a", "target": "a", "relationship": "S"}]}""",
      "missing source" -> """{"nodes": [{"id": "a", "label": "X"}], "edges": [{"source": "ghost", "target": "a", "relationship": "R"}, {"source": "a", "target": "a", "relationship": "S"}]}"""
    )

    inputs.foreach { case (name, input) =>
      withClue(name) {
        val result = tolerant(input)
        result.graph.edges shouldBe List(Edge("a", "a", "S"))
        result.dropped.loneElement should include("ghost")
      }
    }
  }

  test("an edge with an empty or whitespace-only relationship is dropped, the rest kept (#3334)") {
    val json =
      """{
        |  "nodes": [{"id": "a", "label": "A"}, {"id": "b", "label": "B"}],
        |  "edges": [
        |    {"source": "a", "target": "b", "relationship": ""},
        |    {"source": "a", "target": "b", "relationship": "KNOWS"},
        |    {"source": "b", "target": "a", "relationship": "  "}
        |  ]
        |}""".stripMargin
    parsed(json).edges shouldBe List(Edge("a", "b", "KNOWS"))
  }

  test("two nodes with the same id merge, the first's label and values winning, and the merge is reported (#2978)") {
    val result = tolerant(
      """{"nodes": [{"id": "a", "label": "X", "properties": {"name": "A", "x": 1}},
        |           {"id": "a", "label": "Y", "properties": {"name": "B", "y": 2}}, {"id": "b", "label": "Z"}],
        | "edges": [{"source": "a", "target": "b", "relationship": "R"}]}""".stripMargin
    )

    result.graph.nodes.keySet shouldBe Set("a", "b")
    result.graph.nodes("a") shouldBe Node(
      "a",
      "X",
      Map("name" -> ujson.Str("A"), "x" -> ujson.Num(1), "y" -> ujson.Num(2))
    )
    result.graph.edges.map(e => (e.source, e.target)) shouldBe List(("a", "b"))
    result.dropped.loneElement should include("repeats")
  }

  // ---------------------------------------------------------------------------
  // A top-level value that is not an object
  // ---------------------------------------------------------------------------

  // A model can answer with any JSON value. Only an object can hold a graph, so every other
  // top-level value is a `ProcessingError` under the caller's error code, never an exception.
  List(
    "array"            -> "[]",
    "array of objects" -> """[{"nodes": [], "edges": []}]""",
    "string"           -> "\"nodes\"",
    "number"           -> "42",
    "null"             -> "null",
    "true"             -> "true",
    "false"            -> "false",
    "fenced array"     -> "```json\n[]\n```",
    "fenced string"    -> "```\n\"edges\"\n```"
  ).foreach { case (name, input) =>
    test(s"a top-level $name is a ProcessingError that names the required fields") {
      val error = processingError(input)

      error.operation shouldBe ErrorCode
      error.message should include("nodes")
      error.message should include("edges")
    }
  }

  // ---------------------------------------------------------------------------
  // Nesting depth: the reply is model output. A reply nested too deeply is refused before it is
  // parsed, because every later traversal of the value (rendering it into a log line or an error
  // message, serialising the graph) recurses once per level, and a StackOverflowError is not caught
  // by `Try`, so it would escape `parse` (#1562). Run on a 1 MB stack so the outcome does not depend
  // on the JVM's default stack size; the outcome is reduced inside it so no deep value is rendered.
  // ---------------------------------------------------------------------------

  test("a reply nested too deeply is a ProcessingError naming the limit, not parsed") {
    val inputs = List(
      "unbalanced arrays"  -> ("[" * 100000),
      "balanced arrays"    -> ("[" * 100000 + "]" * 100000),
      "balanced objects"   -> ("{\"nodes\":" * 100000 + "1" + "}" * 100000),
      "objects in a fence" -> ("```json\n" + "{\"nodes\":" * 100000 + "1" + "}" * 100000 + "\n```")
    )
    inputs.foreach { case (name, input) =>
      withClue(name) {
        org.llm4s.testutil.SmallStack.run(parse(input).left.map(e => (e, e.message)).map(_ => "a graph")) match {
          case Right(Left((e: ProcessingError, message))) =>
            e.operation shouldBe ErrorCode
            message should include("Failed to parse LLM output as graph")
            message should include("512")
          case Right(other) => fail(s"expected a ProcessingError, got ${other.fold(_.getClass.getName, identity)}")
          case Left(thrown) => fail(s"expected a Left, but parse threw $thrown")
        }
      }
    }
  }

  test("a reply nested 512 levels deep is parsed, 513 is refused") {
    // the document, its nodes array, the node and its properties are four levels; the arrays add the rest
    def nested(depth: Int): String =
      """{"nodes": [{"id": "a", "label": "X", "properties": {"deep": """ + "[" * (depth - 4) + "]" * (depth - 4) +
        """}}], "edges": []}"""
    org.llm4s.testutil.SmallStack.run(parse(nested(512))).map(_.map(_.nodes.size)) shouldBe Right(Right(1))
    org.llm4s.testutil.SmallStack.run(parse(nested(513))).map(_.isLeft) shouldBe Right(true)
  }

  // ---------------------------------------------------------------------------
  // What a failure logs. The reply is model output and can be megabytes, and it echoes the documents
  // the graph was extracted from, so the ERROR line a failure writes carries a bounded preview of
  // it, never the whole reply (#1635).
  // ---------------------------------------------------------------------------

  private val twoHundredKb: Int = 200 * 1024

  private def capturingErrors[A](body: => A): (A, Seq[String]) = {
    val logger   = LoggerFactory.getLogger(GraphJsonParser.getClass).asInstanceOf[LogbackLogger]
    val appender = new ListAppender[ILoggingEvent]()
    val previous = logger.getLevel
    appender.start()
    logger.addAppender(appender)
    logger.setLevel(Level.ERROR)
    val result =
      try body
      finally {
        logger.detachAppender(appender)
        logger.setLevel(previous)
      }
    (result, appender.list.asScala.toSeq.map(_.getFormattedMessage))
  }

  private def assertBoundedErrorLine(logged: Seq[String], replyLength: Int, prefix: String): Unit = {
    logged should have size 1
    val line = logged.head
    line should startWith(prefix)
    line.length should be <= 1024
    line should include(s"original length: $replyLength")
  }

  test("a 200 KB reply that is not JSON logs one ERROR line bounded to a preview, not the whole reply") {
    val reply = "{" + "x" * twoHundredKb

    val (result, logged) = capturingErrors(parse(reply))

    result.isLeft shouldBe true
    assertBoundedErrorLine(logged, reply.length, "Failed to parse graph JSON")
  }

  test("a 200 KB reply nested too deeply logs one ERROR line bounded to a preview") {
    val reply = "[" * twoHundredKb

    val (result, logged) = capturingErrors(org.llm4s.testutil.SmallStack.run(parse(reply)))

    result.map(_.isLeft) shouldBe Right(true)
    assertBoundedErrorLine(logged, reply.length, "Failed to parse graph JSON")
  }

  test("a 200 KB JSON reply whose structure is not a graph logs one ERROR line bounded to a preview") {
    // valid JSON, but its nodes are not an array, so extraction fails after parsing
    val reply = s"""{"nodes": "${"x" * twoHundredKb}", "edges": []}"""

    val (result, logged) = capturingErrors(parse(reply))

    result.isLeft shouldBe true
    assertBoundedErrorLine(logged, reply.length, "Failed to extract graph structure from JSON")
  }

  test("a short reply is logged whole") {
    val reply = """{"nodes":"none","edges":[]}"""

    val (_, logged) = capturingErrors(parse(reply))

    logged should have size 1
    logged.head should include(reply)
    (logged.head should not).include("original length")
  }

  test("a reply echoing credentials is logged redacted (#1674)") {
    val reply = "{ not json\n" + EchoedCredentials.Text

    val (result, logged) = capturingErrors(parse(reply))

    result.isLeft shouldBe true
    logged should have size 1
    logged.head should include("[REDACTED]")
    EchoedCredentials.leaked(logged.head) shouldBe empty
  }

  test("a key straddling the preview's cut point is redacted before the cut, not left as a fragment (#1674)") {
    val key   = "sk-proj-" + ("abc123def456ghi789jk" * 2)
    val lead  = "{ not json " + "x" * (512 - "{ not json ".length - "sk-proj-".length - 10)
    val reply = lead + key + " " + "y" * 2000

    val (_, logged) = capturingErrors(parse(reply))

    logged should have size 1
    (logged.head should not).include("sk-proj-abc123def4")
  }
}
