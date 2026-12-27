package org.llm4s.samples.knowledge

import org.llm4s.error.ValidationError
import org.llm4s.knowledgegraph.Graph
import org.llm4s.knowledgegraph.extraction.{
  DocumentSource,
  ExtractionSchema,
  KnowledgeGraphGenerator,
  SchemaGuidedExtractor,
  SchemaValidator,
  ValidationResult
}
import org.llm4s.knowledgegraph.storage.{ Direction, EdgeNodePair, InMemoryGraphStore }
import org.llm4s.testkit.{ RecordedCall, Reply, ScriptedLLMClient }
import org.llm4s.types.Result

/**
 * Offline knowledge-graph extraction with `KnowledgeGraphGenerator` and `SchemaGuidedExtractor` against a scripted
 * model, storing multiple documents under source-prefixed IDs and filtering out-of-schema entities with
 * `SchemaValidator`.
 *
 * See `docs/guide/knowledge-graph.md` for configuring a live provider and graph store.
 *
 * Run with no API key and no network:
 * `sbt "samples/runMain org.llm4s.samples.knowledge.OfflineGraphExtractionExample"`
 */
object OfflineGraphExtractionExample {

  val DocAliceSource: DocumentSource = DocumentSource("doc-alice", "Alice profile")
  val DocBobSource: DocumentSource   = DocumentSource("doc-bob", "Bob profile")

  val DocAliceText: String = "Alice works at Acme Corp as a Staff Engineer."
  val DocBobText: String   = "Bob works at Beta Labs as a Platform Lead."
  val SchemaText: String   = "Carol works at Acme Corp and writes Scala."

  val EntityTypes: Seq[String]   = Seq("Person", "Organization")
  val RelationTypes: Seq[String] = Seq("WORKS_AT")

  val Schema: ExtractionSchema = ExtractionSchema.simple(
    entityTypes = EntityTypes,
    relationshipTypes = RelationTypes,
    allowOutOfSchema = false
  )

  private val docAliceReply =
    """```json
      |{
      |  "nodes": [
      |    {"id": "1", "label": "Person", "properties": {"name": "Alice", "role": "Staff Engineer"}},
      |    {"id": "2", "label": "Organization", "properties": {"name": "Acme Corp"}}
      |  ],
      |  "edges": [
      |    {"source": "1", "target": "2", "relationship": "WORKS_AT", "properties": {}}
      |  ]
      |}
      |```""".stripMargin

  private val docBobReply =
    """```json
      |{
      |  "nodes": [
      |    {"id": "1", "label": "Person", "properties": {"name": "Bob", "role": "Platform Lead"}},
      |    {"id": "2", "label": "Organization", "properties": {"name": "Beta Labs"}}
      |  ],
      |  "edges": [
      |    {"source": "1", "target": "2", "relationship": "WORKS_AT", "properties": {}}
      |  ]
      |}
      |```""".stripMargin

  private val schemaGuidedReply =
    """```json
      |{
      |  "nodes": [
      |    {"id": "1", "label": "Person", "properties": {"name": "Carol"}},
      |    {"id": "2", "label": "Organization", "properties": {"name": "Acme Corp"}},
      |    {"id": "3", "label": "Technology", "properties": {"name": "Scala"}}
      |  ],
      |  "edges": [
      |    {"source": "1", "target": "2", "relationship": "WORKS_AT", "properties": {}},
      |    {"source": "1", "target": "3", "relationship": "USES", "properties": {}}
      |  ]
      |}
      |```""".stripMargin

  final private[samples] case class Report(
    storedGraph: Graph,
    aliceNeighbors: Seq[EdgeNodePair],
    rawSchemaGraph: Graph,
    schemaValidation: ValidationResult,
    recordedCalls: Vector[RecordedCall]
  )

  def main(args: Array[String]): Unit =
    run() match {
      case Right(report) => render(report).foreach(println)
      case Left(error) =>
        println(s"Offline graph extraction example failed: ${error.formatted}")
        sys.exit(1)
    }

  private[samples] def run(): Result[Report] = {
    val client = ScriptedLLMClient.sequence(
      Reply.text(docAliceReply),
      Reply.text(docBobReply),
      Reply.text(schemaGuidedReply)
    )
    val store     = new InMemoryGraphStore()
    val generator = new KnowledgeGraphGenerator(client, store)
    val extractor = new SchemaGuidedExtractor(client)
    val validator = new SchemaValidator(Schema)

    for {
      _              <- generator.extract(DocAliceText, DocAliceSource, EntityTypes.toList, RelationTypes.toList)
      _              <- generator.extract(DocBobText, DocBobSource, EntityTypes.toList, RelationTypes.toList)
      storedGraph    <- store.loadAll()
      aliceNeighbors <- store.getNeighbors(s"${DocAliceSource.id}__1", Direction.Outgoing)
      rawSchemaGraph <- extractor.extract(SchemaText, Schema)
      _              <- client.assertExhausted().left.map(msg => ValidationError("scripted client", msg))
    } yield Report(
      storedGraph = storedGraph,
      aliceNeighbors = aliceNeighbors,
      rawSchemaGraph = rawSchemaGraph,
      schemaValidation = validator.validate(rawSchemaGraph),
      recordedCalls = client.calls
    )
  }

  private[samples] def render(report: Report): Seq[String] = {
    val storedNodes = report.storedGraph.nodes.values.toSeq
      .sortBy(_.id)
      .map(n => s"  ${n.id} (${n.label}): ${n.properties.get("name").flatMap(_.strOpt).getOrElse("")}")
    val neighbors = report.aliceNeighbors.map { pair =>
      s"  ${pair.edge.source} --${pair.edge.relationship}--> ${pair.node.id} (${pair.node.properties.get("name").flatMap(_.strOpt).getOrElse("")})"
    }
    val keptNodes = report.schemaValidation.validGraph.nodes.values.toSeq
      .sortBy(_.id)
      .map(n => s"  ${n.id} (${n.label}): ${n.properties.get("name").flatMap(_.strOpt).getOrElse("")}")
    val droppedNodes = report.schemaValidation.outOfSchemaNodes
      .sortBy(_.id)
      .map(n => s"${n.id} (${n.label})")

    Seq(
      "Offline knowledge-graph extraction",
      "",
      s"1. Stored ${report.storedGraph.nodes.size} namespaced nodes across two documents:"
    ) ++ storedNodes ++ Seq(
      s"2. Outgoing neighbors of ${DocAliceSource.id}__1:"
    ) ++ neighbors ++ Seq(
      s"3. Schema-guided extraction kept ${report.schemaValidation.validGraph.nodes.size} nodes (dropped: ${droppedNodes
          .mkString(", ")}):"
    ) ++ keptNodes
  }
}
