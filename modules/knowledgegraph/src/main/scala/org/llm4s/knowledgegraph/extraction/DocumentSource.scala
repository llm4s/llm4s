package org.llm4s.knowledgegraph.extraction

import org.llm4s.error.ValidationError
import org.llm4s.knowledgegraph.{ Edge, Graph, Node }
import org.llm4s.types.Result

/**
 * Represents a source document from which knowledge graph entities were extracted.
 *
 * @param id Unique identifier for the document
 * @param title Human-readable title or filename
 * @param metadata Additional metadata about the document (e.g., author, date, URL)
 */
case class DocumentSource(
  id: String,
  title: String = "",
  metadata: Map[String, String] = Map.empty
)

object DocumentSource {

  /**
   * Checks that every source id is non-blank and that no two sources share one: the id namespaces a document's node
   * ids, so a shared id would make two documents' entities overwrite each other (#2966).
   */
  private[knowledgegraph] def validateIds(sources: Seq[DocumentSource]): Result[Unit] = {
    val blank      = sources.count(_.id.trim.isEmpty)
    val duplicates = sources.map(_.id).groupBy(identity).collect { case (id, ids) if ids.size > 1 => id }.toSeq.sorted
    val problems =
      (if (blank > 0) Seq(s"$blank source id(s) are blank") else Seq.empty) ++
        duplicates.map(id => s"source id '$id' is used by more than one document")
    if (problems.isEmpty) Right(()) else Left(ValidationError("DocumentSource.id", problems))
  }
}

/**
 * Represents a violation found during schema validation.
 *
 * @param description Human-readable description of the violation
 * @param entityId Optional ID of the entity involved
 * @param violationType Category of violation (e.g., "out_of_schema_entity", "invalid_relationship_endpoint")
 */
case class SchemaViolation(
  description: String,
  entityId: Option[String] = None,
  violationType: String = "unknown"
)

/**
 * Result of validating an extracted graph against an ExtractionSchema.
 *
 * @param validGraph Graph containing only nodes/edges that conform to the schema
 * @param outOfSchemaNodes Nodes whose label does not match any schema entity type
 * @param outOfSchemaEdges Edges whose relationship does not match any schema relationship type
 * @param violations Specific constraint violations found during validation
 */
case class ValidationResult(
  validGraph: Graph,
  outOfSchemaNodes: List[Node],
  outOfSchemaEdges: List[Edge],
  violations: List[SchemaViolation]
) {

  /** True if the graph fully conforms to the schema with no violations. */
  def isFullyValid: Boolean = outOfSchemaNodes.isEmpty && outOfSchemaEdges.isEmpty && violations.isEmpty
}

/**
 * A property that merged nodes disagreed on: [[EntityLinker]] kept one value and dropped the others (#3335).
 *
 * The canonical node's value wins; a property it lacks is taken from the merged nodes in id order, and a later merged
 * node's different value is then dropped. Ids are those of the merge that dropped the values: a canonical node merged
 * again later (by the model-driven pass, or a later link) appears under its own id here.
 *
 * @param canonicalId The id of the node the others merged into
 * @param key The property key
 * @param keptValue The value the merged node kept
 * @param droppedValues Each merged node's dropped value, by that node's id
 */
final case class PropertyConflict(
  canonicalId: String,
  key: String,
  keptValue: ujson.Value,
  droppedValues: Map[String, ujson.Value]
) {

  /** The ids of the merged nodes whose value was dropped. */
  def mergedIds: Set[String] = droppedValues.keySet
}

/**
 * A graph with source provenance tracking.
 *
 * Wraps a standard `Graph` with metadata about which documents contributed
 * each node and edge. The underlying `Graph` remains a pure data structure;
 * provenance is tracked externally.
 *
 * @example
 * {{{
 * val doc = DocumentSource("doc1", "Annual Report")
 * val graph = Graph.empty
 *   .addNode(Node("alice", "Person"))
 *   .addEdge(Edge("alice", "acme", "WORKS_FOR"))
 *
 * val tracked = SourceTrackedGraph.fromGraph(graph, doc)
 * tracked.getNodeSources("alice") // Set(doc)
 * }}}
 *
 * @param graph The underlying knowledge graph
 * @param sources All document sources that contributed to this graph
 * @param nodeSources Mapping of node ID to the set of source document IDs that contributed it
 * @param edgeSources Mapping of each edge's identity, `Edge.key` = (source, target, relationship), to the set of source
 *                    document IDs; one entry per edge of `graph`, as `Graph.merge` keeps one edge per key (#2977)
 * @param propertyConflicts Every property value [[EntityLinker.linkTracked]] dropped when merging nodes that disagreed,
 *                          in the order the merges happened, accumulated across links of this graph (#3335)
 */
case class SourceTrackedGraph(
  graph: Graph,
  sources: Seq[DocumentSource],
  nodeSources: Map[String, Set[String]],
  edgeSources: Map[(String, String, String), Set[String]],
  propertyConflicts: List[PropertyConflict] = Nil
) {

  /**
   * Adds a document's extracted graph to this tracked graph, merging nodes/edges
   * and recording provenance.
   *
   * Node IDs are namespaced with the document source ID before merging to prevent
   * silent overwrites when two documents produce the same LLM-generated IDs.
   * Entity linking (run afterwards by [[MultiDocumentGraphBuilder]]) is responsible
   * for collapsing semantically equivalent nodes across documents.
   *
   * @param docGraph The graph extracted from the document
   * @param source   The document source metadata
   * @return A new SourceTrackedGraph with the document incorporated
   */
  def addDocument(docGraph: Graph, source: DocumentSource): SourceTrackedGraph = {
    val remapped    = SourceTrackedGraph.namespaced(docGraph, source.id)
    val mergedGraph = graph.merge(remapped)

    val updatedNodeSources = remapped.nodes.keys.foldLeft(nodeSources) { (acc, nodeId) =>
      val existing = acc.getOrElse(nodeId, Set.empty)
      acc + (nodeId -> (existing + source.id))
    }

    val updatedEdgeSources = remapped.edges.foldLeft(edgeSources) { (acc, edge) =>
      val key      = (edge.source, edge.target, edge.relationship)
      val existing = acc.getOrElse(key, Set.empty)
      acc + (key -> (existing + source.id))
    }

    val updatedSources = if (sources.exists(_.id == source.id)) sources else sources :+ source

    copy(
      graph = mergedGraph,
      sources = updatedSources,
      nodeSources = updatedNodeSources,
      edgeSources = updatedEdgeSources
    )
  }

  /**
   * Returns the document sources that contributed a given node.
   *
   * @param nodeId The node ID to look up
   * @return Set of DocumentSource objects that contributed this node
   */
  def getNodeSources(nodeId: String): Set[DocumentSource] = {
    val sourceIds = nodeSources.getOrElse(nodeId, Set.empty)
    sources.filter(s => sourceIds.contains(s.id)).toSet
  }

  /**
   * Returns the document sources that contributed a given edge.
   *
   * @param source The source node ID
   * @param target The target node ID
   * @param relationship The relationship type
   * @return Set of DocumentSource objects that contributed this edge
   */
  def getEdgeSources(source: String, target: String, relationship: String): Set[DocumentSource] = {
    val key       = (source, target, relationship)
    val sourceIds = edgeSources.getOrElse(key, Set.empty)
    sources.filter(s => sourceIds.contains(s.id)).toSet
  }

  /**
   * Replaces the underlying graph (e.g., after entity linking) while preserving source tracking.
   * Node/edge source mappings are preserved as-is; callers performing node merges should
   * update the mappings via `withUpdatedNodeSources` / `withUpdatedEdgeSources`.
   *
   * @param newGraph The replacement graph
   * @return A new SourceTrackedGraph with the updated graph
   */
  def withGraph(newGraph: Graph): SourceTrackedGraph = copy(graph = newGraph)

  /**
   * Returns a new SourceTrackedGraph with updated node source mappings.
   *
   * @param newNodeSources The replacement node source mappings
   * @return A new SourceTrackedGraph with updated mappings
   */
  def withUpdatedNodeSources(newNodeSources: Map[String, Set[String]]): SourceTrackedGraph =
    copy(nodeSources = newNodeSources)

  /**
   * Returns a new SourceTrackedGraph with updated edge source mappings.
   *
   * @param newEdgeSources The replacement edge source mappings
   * @return A new SourceTrackedGraph with updated mappings
   */
  def withUpdatedEdgeSources(newEdgeSources: Map[(String, String, String), Set[String]]): SourceTrackedGraph =
    copy(edgeSources = newEdgeSources)

  /**
   * Returns a new SourceTrackedGraph with these property conflicts in place of the current ones.
   *
   * @param conflicts The replacement property conflicts
   * @return A new SourceTrackedGraph with the given conflicts
   */
  def withPropertyConflicts(conflicts: List[PropertyConflict]): SourceTrackedGraph =
    copy(propertyConflicts = conflicts)
}

object SourceTrackedGraph {

  /**
   * Remaps all node IDs in a graph by prefixing them with a namespace string, as `<namespace>__<id>`.
   *
   * LLM-generated node IDs are arbitrary (often "1", "2", etc.) and will collide
   * across documents. This ensures each document's nodes occupy a distinct ID space
   * before being merged into a shared graph or store.
   *
   * @param g         The graph whose IDs should be remapped
   * @param namespace The prefix to apply (typically the document source ID)
   * @return A new graph with all node IDs and edge source/target references updated
   */
  private[knowledgegraph] def namespaced(g: Graph, namespace: String): Graph = prefixed(g, s"${namespace}__")

  /** `g` with `prefix` before every node id, in the nodes and the edges. */
  private[knowledgegraph] def prefixed(g: Graph, prefix: String): Graph = {
    def remap(id: String): String = s"$prefix$id"

    val remappedNodes = g.nodes.map { case (id, node) =>
      remap(id) -> node.copy(id = remap(id))
    }

    val remappedEdges = g.edges.map(edge => edge.copy(source = remap(edge.source), target = remap(edge.target)))

    Graph(remappedNodes, remappedEdges)
  }

  /** Creates an empty source-tracked graph. */
  def empty: SourceTrackedGraph = SourceTrackedGraph(Graph.empty, Seq.empty, Map.empty, Map.empty)

  /**
   * Wraps an existing graph with provenance from a single document source.
   *
   * @param graph The graph to wrap
   * @param source The document source that produced the graph
   * @return A SourceTrackedGraph with all nodes/edges attributed to the given source, repeated edges combined as
   *         `Graph.merge` combines them
   */
  def fromGraph(graph: Graph, source: DocumentSource): SourceTrackedGraph = {
    // an extractor's Graph may repeat an edge: combine repeats by the identity rule, so there is one per entry (#2977)
    val distinct = graph.copy(edges = Graph.distinctEdges(graph.edges))
    val nodeSrcs = distinct.nodes.keys.map(id => id -> Set(source.id)).toMap
    val edgeSrcs = distinct.edges.map(e => e.key -> Set(source.id)).toMap
    SourceTrackedGraph(distinct, Seq(source), nodeSrcs, edgeSrcs)
  }
}
