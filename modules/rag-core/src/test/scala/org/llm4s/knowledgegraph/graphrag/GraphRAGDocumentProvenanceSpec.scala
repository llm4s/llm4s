package org.llm4s.knowledgegraph.graphrag

import org.llm4s.knowledgegraph.{ DocumentProvenance, Edge, Graph, Node }
import org.llm4s.vectorstore.HybridSearchResult
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

/** Hybrid GraphRAG links a vector hit to the graph by the document provenance ingest records (#2980). */
class GraphRAGDocumentProvenanceSpec extends AnyFunSuite with Matchers {

  private def person(id: String, name: String, docs: String*): Node =
    DocumentProvenance.withSources(Node(id, "Person", Map("name" -> ujson.Str(name))), docs.toSet)

  private val graph = Graph(
    Map(
      "doc1__alice" -> person("doc1__alice", "Alice", "doc1"),
      "doc2__bob"   -> person("doc2__bob", "Bob", "doc2", "doc3")
    ),
    List(Edge("doc1__alice", "doc2__bob", "KNOWS"))
  )

  private def hit(docId: String) =
    HybridSearchResult(
      id = s"$docId-chunk-0",
      content = "unrelated words",
      score = 0.8,
      metadata = Map("docId" -> docId)
    )

  test("resolveSeedsFromVector seeds from the nodes whose recorded provenance lists the hit's document") {
    GraphRAG.resolveSeedsFromVector(Seq(hit("doc1")), graph) shouldBe Set("doc1__alice")
    GraphRAG.resolveSeedsFromVector(Seq(hit("doc3")), graph) shouldBe Set("doc2__bob")
  }

  test("rankHybridHits scores a node by the vector hits from the documents it came from") {
    val hits =
      GraphRAG.rankHybridHits(graph, Map("doc1__alice" -> 0, "doc2__bob" -> 1), Seq(hit("doc2")), GraphRAGConfig())
    hits.find(_.node.id == "doc2__bob").map(_.vectorScore) shouldBe Some(0.8)
    hits.find(_.node.id == "doc1__alice").map(_.vectorScore) shouldBe Some(0.0)
  }
}
