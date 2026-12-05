package org.llm4s.knowledgegraph.query

import org.llm4s.knowledgegraph.{ DocumentProvenance, Edge, Node }
import org.llm4s.knowledgegraph.storage.InMemoryGraphStore
import org.llm4s.knowledgegraph.tool.GraphQueryTool
import org.llm4s.toolapi.{ ToolCallRequest, ToolRegistry }
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

/** Graph QA citations name the nodes and edges the answer was given and their source documents (#2979). */
class GraphQACitationSpec extends AnyFunSuite with Matchers {

  private def person(i: Int, docs: String*): Node =
    DocumentProvenance.withSources(
      Node(
        f"p$i%02d",
        "Person",
        Map(
          "name"  -> ujson.Str(s"Person $i"),
          "age"   -> ujson.Num(i.toDouble),
          "city"  -> ujson.Str("Paris"),
          "title" -> ujson.Str("Engineer")
        )
      ),
      docs.toSet
    )

  private def knows(i: Int, docs: String*): Edge =
    DocumentProvenance.withSources(Edge(f"p$i%02d", f"p${i + 1}%02d", "KNOWS"), docs.toSet)

  /** 50 people with four properties each, in a chain of KNOWS edges. */
  private def chain: InMemoryGraphStore = {
    val s = new InMemoryGraphStore()
    (1 to 50).foreach(i => s.upsertNode(person(i, s"doc$i")))
    (1 until 50).foreach(i => s.upsertEdge(knows(i, s"doc$i", "shared")))
    s
  }

  private def ask(store: InMemoryGraphStore, config: GraphQAConfig, query: GraphQuery) = {
    val llm = new ScriptedLLM("[]", "answer")
    val r   = new GraphQAPipeline(llm, store, config).askWithQuery("?", query).fold(e => fail(e.message), identity)
    (r, llm)
  }

  test("one citation per node, whatever its properties, so relationships are cited too") {
    // A hub knowing 60 people: before #2979, 50 nodes of 4 properties filled the citation cap with properties
    val star = new InMemoryGraphStore()
    star.upsertNode(person(0))
    (1 to 60).foreach { i =>
      star.upsertNode(person(i))
      star.upsertEdge(Edge("p00", f"p$i%02d", "KNOWS"))
    }
    val (r, _)         = ask(star, GraphQAConfig(useRanking = false), GraphQuery.FindNeighbors("p00"))
    val (edges, nodes) = r.citations.partition(_.isEdge)
    nodes should have size 20
    nodes.map(_.nodeId).distinct should have size 20
    edges should have size 20
  }

  test("each citation names the documents of its node or edge") {
    val (r, _) = ask(chain, GraphQAConfig(useRanking = false), GraphQuery.FindNeighbors("p01", maxDepth = 1))
    r.citations should contain(Citation("p01", "Person", documents = Seq("doc1")))
    r.citations should contain(Citation("p02", "Person", documents = Seq("doc2")))
    r.citations should contain(Citation("p01", "Person", Some("KNOWS"), Some("p02"), Seq("doc1", "shared")))
    r.sourceDocuments shouldBe Seq("doc1", "doc2", "shared")
  }

  test("the caps apply per kind") {
    val config = GraphQAConfig(useRanking = false).withMaxNodeCitations(2).withMaxEdgeCitations(1)
    val (r, _) = ask(chain, config, GraphQuery.FindNeighbors("p01", maxDepth = 3))
    r.citations.count(!_.isEdge) shouldBe 2
    r.citations.count(_.isEdge) shouldBe 1
    val none = GraphQAConfig(useRanking = false).withMaxNodeCitations(0).withMaxEdgeCitations(0)
    ask(chain, none, GraphQuery.FindNeighbors("p01"))._1.citations shouldBe empty
  }

  test("the edges of a path are cited once each") {
    val (r, _) = ask(chain, GraphQAConfig(useRanking = false, maxHops = 0), GraphQuery.FindPath("p01", "p04"))
    val edges  = r.citations.filter(_.isEdge).map(c => (c.nodeId, c.targetId.get))
    (edges should contain).allOf(("p01", "p02"), ("p02", "p03"), ("p03", "p04"))
    edges.distinct shouldBe edges
  }

  test("an element with no recorded provenance is cited with no documents") {
    val s = new InMemoryGraphStore()
    s.upsertNode(Node("a", "Person", Map("name" -> ujson.Str("A"))))
    val (r, _) = ask(s, GraphQAConfig(useRanking = false), GraphQuery.DescribeNode("a"))
    r.citations shouldBe Seq(Citation("a", "Person"))
    r.sourceDocuments shouldBe empty
  }

  test("the provenance property is cited, not shown to the model as a fact") {
    val (_, llm) = ask(chain, GraphQAConfig(useRanking = false), GraphQuery.DescribeNode("p01"))
    llm.prompts.last should include("name: Person 1")
    (llm.prompts.last should not).include(DocumentProvenance.SourcesKey)
  }

  test("includeCitations = false cites nothing") {
    val (r, _) = ask(chain, GraphQAConfig(useRanking = false, includeCitations = false), GraphQuery.DescribeNode("p01"))
    r.citations shouldBe empty
  }

  test("the translator's schema leaves the provenance property out") {
    val translator = new GraphQueryTranslator(new ScriptedLLM("{}"), chain)
    val schema     = translator.buildSchemaContext().fold(e => fail(e.message), identity)
    schema should include("name")
    (schema should not).include(DocumentProvenance.SourcesKey)
  }

  test("the graph_query tool shows each citation's edge and documents") {
    val llm  = new ScriptedLLM("[]", """{"type": "find_neighbors", "node_id": "p01", "max_depth": 1}""", "answer")
    val tool = GraphQueryTool.toolSafe(llm, chain, GraphQAConfig(useRanking = false, maxHops = 0)).toOption.get
    val out = ToolRegistry
      .of(Seq(tool))
      .flatMap(_.execute(ToolCallRequest("graph_query", ujson.Obj("question" -> "Who does p01 know?"))))
      .fold(e => fail(e.toString), identity)
    val cites = out("citations").arr.map(_.str)
    cites should contain("[Person] p01 (documents: doc1)")
    cites should contain("[Person] p01 -[KNOWS]-> p02 (documents: doc1, shared)")
  }
}
