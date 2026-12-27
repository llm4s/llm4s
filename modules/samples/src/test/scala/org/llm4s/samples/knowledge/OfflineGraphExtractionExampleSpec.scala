package org.llm4s.samples.knowledge

import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class OfflineGraphExtractionExampleSpec extends AnyFlatSpec with Matchers with EitherValues {
  import OfflineGraphExtractionExample.*

  private lazy val report = OfflineGraphExtractionExample.run().value

  "OfflineGraphExtractionExample" should "prefix stored node ids with each document source id and keep both documents" in {
    report.storedGraph.nodes.keySet shouldBe Set(
      s"${DocAliceSource.id}__1",
      s"${DocAliceSource.id}__2",
      s"${DocBobSource.id}__1",
      s"${DocBobSource.id}__2"
    )
    report.storedGraph.nodes(s"${DocAliceSource.id}__1").properties("name").str shouldBe "Alice"
    report.storedGraph.nodes(s"${DocBobSource.id}__1").properties("name").str shouldBe "Bob"
    report.storedGraph.edges should have size 2
  }

  it should "find the scripted neighbor and edge for the queried person" in {
    report.aliceNeighbors should have size 1
    val pair = report.aliceNeighbors.head
    pair.edge.source shouldBe s"${DocAliceSource.id}__1"
    pair.edge.target shouldBe s"${DocAliceSource.id}__2"
    pair.edge.relationship shouldBe "WORKS_AT"
    pair.node.id shouldBe s"${DocAliceSource.id}__2"
    pair.node.properties("name").str shouldBe "Acme Corp"
  }

  it should "drop out-of-schema nodes and edges via SchemaValidator while keeping valid entities" in {
    report.rawSchemaGraph.nodes.keySet shouldBe Set("1", "2", "3")

    val valid = report.schemaValidation.validGraph
    valid.nodes.keySet shouldBe Set("1", "2")
    valid.nodes.values.map(_.label).toSet shouldBe Set("Person", "Organization")
    valid.edges.map(_.relationship) shouldBe Seq("WORKS_AT")

    report.schemaValidation.outOfSchemaNodes.map(n => n.id -> n.label) shouldBe List("3" -> "Technology")
  }

  it should "send a prompt naming the schema entity types to the scripted model" in {
    report.recordedCalls should have size 3
    val schemaPrompt = report.recordedCalls(2).lastUserText.getOrElse(fail("missing user prompt on schema call"))
    EntityTypes.foreach(entityType => schemaPrompt should include(entityType))
    RelationTypes.foreach(relType => schemaPrompt should include(relType))
  }

  it should "render deterministic output showing namespaced ids, neighbors, and kept nodes" in {
    val lines = OfflineGraphExtractionExample.render(report)
    lines.exists(_.contains("doc-alice__1 (Person): Alice")) shouldBe true
    lines.exists(_.contains("doc-bob__1 (Person): Bob")) shouldBe true
    lines.exists(_.contains("doc-alice__1 --WORKS_AT--> doc-alice__2")) shouldBe true
    lines.exists(_.contains("dropped: 3 (Technology)")) shouldBe true
  }
}
