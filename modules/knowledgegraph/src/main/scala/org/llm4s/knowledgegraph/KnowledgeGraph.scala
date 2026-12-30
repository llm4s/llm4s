package org.llm4s.knowledgegraph

import org.llm4s.types.Result
import org.llm4s.error.ProcessingError

/**
 * Represents a node (entity) in the knowledge graph.
 *
 * @example
 * {{{
 * val person = Node("alice", "Person", Map("name" -> ujson.Str("Alice Smith")))
 * val org = Node("acme", "Organization")
 * }}}
 *
 * @param id Unique identifier for the node
 * @param label The type or category of the entity (e.g., "Person", "Organization")
 * @param properties Additional attributes of the entity (preserves JSON types)
 */
case class Node(
  id: String,
  label: String,
  properties: Map[String, ujson.Value] = Map.empty
)

/**
 * Represents an edge (relationship) between two nodes.
 *
 * An edge is identified by its [[key]], `(source, target, relationship)`, compared exactly (#2977): between two nodes
 * there is at most one edge per relationship type and direction, in [[Graph]], every
 * [[org.llm4s.knowledgegraph.storage.GraphStore]] and the provenance of
 * [[org.llm4s.knowledgegraph.extraction.SourceTrackedGraph]]. Its properties are not part of its identity.
 *
 * @example
 * {{{
 * val worksFor = Edge("alice", "acme", "WORKS_FOR")
 * val located = Edge("acme", "sf", "LOCATED_IN", Map("since" -> ujson.Str("2020")))
 * }}}
 *
 * @param source The ID of the source node
 * @param target The ID of the target node
 * @param relationship The type of relationship (e.g., "WORKS_FOR", "LOCATED_IN")
 * @param properties Additional attributes of the relationship (preserves JSON types)
 */
case class Edge(
  source: String,
  target: String,
  relationship: String,
  properties: Map[String, ujson.Value] = Map.empty
) {

  /** The edge's identity, `(source, target, relationship)`: two edges with the same key are the same edge. */
  def key: (String, String, String) = (source, target, relationship)
}

/**
 * Represents a Knowledge Graph containing nodes and edges.
 *
 * [[addEdge]] and [[merge]] keep one edge per [[Edge.key]] (#2977): a repeated edge is combined into the first one, in
 * its position, with the properties merged and the later value winning. A `Graph` built directly with the
 * constructor is not checked; `Graph.empty.merge(graph)` collapses its repeated edges the same way.
 *
 * @example
 * {{{
 * val alice = Node("alice", "Person", Map("name" -> ujson.Str("Alice")))
 * val acme = Node("acme", "Organization", Map("name" -> ujson.Str("Acme Corp")))
 * val edge = Edge("alice", "acme", "WORKS_FOR")
 *
 * val graph = Graph.empty
 *   .addNode(alice)
 *   .addNode(acme)
 *   .addEdge(edge)
 *
 * graph.getNeighbors("alice") // Set(acme)
 * graph.findNodesByLabel("Person") // List(alice)
 * }}}
 *
 * @param nodes Map of Node ID to Node object
 * @param edges List of Edges in the graph
 */
case class Graph(
  nodes: Map[String, Node],
  edges: List[Edge]
) {

  // Adjacency, built once per graph on first use, in one pass over the edges and in edge-list order (#2976)
  private lazy val outgoingIndex: Map[String, List[Edge]] = edges.groupBy(_.source)
  private lazy val incomingIndex: Map[String, List[Edge]] = edges.groupBy(_.target)
  private lazy val connectedIndex: Map[String, List[Edge]] = {
    val byNode = scala.collection.mutable.HashMap.empty[String, scala.collection.mutable.ListBuffer[Edge]]
    edges.foreach { e =>
      byNode.getOrElseUpdate(e.source, scala.collection.mutable.ListBuffer.empty) += e
      if (e.target != e.source) byNode.getOrElseUpdate(e.target, scala.collection.mutable.ListBuffer.empty) += e
    }
    byNode.view.mapValues(_.toList).toMap
  }

  /**
   * This graph as a Mermaid `flowchart LR`: the nodes in id order, then the edges in the order they were added. Each
   * node is aliased `n0`, `n1`, ... so an id never has to be a legal Mermaid identifier. Every id, label and
   * relationship is escaped as a Mermaid entity code, so none of them can close its quoted string or start a
   * directive, and a relationship that is empty is drawn without a label. An edge whose endpoint is not a node is
   * skipped. Node properties are not rendered.
   */
  def toMermaid: String = GraphDiagrams.mermaid(this)

  /**
   * This graph as a Graphviz `digraph`: the nodes in id order, then the edges in the order they were added. Each node
   * is drawn as `n0`, `n1`, ... with the id and the label as its label. Every quoted string has `\` and `"` escaped
   * and line breaks turned into `\n`, so none of them can close its quote or inject an attribute. An edge whose
   * endpoint is not a node is skipped. Node properties are not rendered.
   */
  def toDot: String = GraphDiagrams.dot(this)

  /**
   * Validates graph integrity - ensures all edge endpoints exist in node set.
   * @return Right(()) if valid, Left(error) if invalid
   */
  def validate(): Result[Unit] = {
    val invalidEdges = edges.filter(edge => !nodes.contains(edge.source) || !nodes.contains(edge.target))

    if (invalidEdges.nonEmpty) {
      val errorMsg = invalidEdges
        .take(5)
        .map { e =>
          val missingSource = if (!nodes.contains(e.source)) s"source=${e.source}" else ""
          val missingTarget = if (!nodes.contains(e.target)) s"target=${e.target}" else ""
          val missing       = List(missingSource, missingTarget).filter(_.nonEmpty).mkString(", ")
          s"Edge(${e.source}->${e.target}): missing nodes: $missing"
        }
        .mkString("; ")

      Left(
        ProcessingError(
          "graph_integrity_violation",
          s"Graph contains ${invalidEdges.size} edge(s) with missing endpoints: $errorMsg"
        )
      )
    } else {
      Right(())
    }
  }

  /**
   * Adds a node to the graph. If a node with the same ID exists, it is replaced.
   *
   * @param node The node to add
   * @return A new graph with the node added
   */
  def addNode(node: Node): Graph = copy(nodes = nodes + (node.id -> node))

  /**
   * Adds an edge to the graph. If an edge with the same [[Edge.key]] exists, it is replaced in place by one whose
   * properties are the existing ones merged with `edge`'s, `edge`'s values winning. Only the first edge with that key
   * is combined: a graph built with the unchecked constructor that already repeats a key keeps its later repeats
   * (`Graph.empty.merge(graph)` collapses them).
   *
   * @param edge The edge to add
   * @return A new graph with the edge appended, or combined into the edge with its key
   */
  def addEdge(edge: Edge): Graph = {
    val i = edges.indexWhere(_.key == edge.key)
    if (i < 0) copy(edges = edges :+ edge)
    else copy(edges = edges.updated(i, Graph.combine(edges(i), edge)))
  }

  /**
   * Merges another graph into this one.
   *
   * A node in both is kept with `other`'s label and the two nodes' properties merged, `other`'s values winning. Edges
   * are kept one per [[Edge.key]], in first-seen order (this graph's first), each combined as [[addEdge]] combines
   * them; repeated edges either graph was built with are collapsed too.
   *
   * @param other The graph to merge in
   * @return A new graph containing nodes and edges from both graphs
   */
  def merge(other: Graph): Graph = {
    val mergedNodes = other.nodes.foldLeft(nodes) { case (acc, (id, node)) =>
      acc.get(id) match {
        case Some(existing) => acc.updated(id, node.copy(properties = existing.properties ++ node.properties))
        case None           => acc.updated(id, node)
      }
    }
    Graph(mergedNodes, Graph.distinctEdges(edges ++ other.edges))
  }

  /**
   * Gets outgoing edges from a node, from an index built on first use, so a call after the first costs the node's
   * degree rather than a scan of every edge.
   *
   * @param nodeId The ID of the source node
   * @return All edges originating from the specified node
   */
  def getOutgoingEdges(nodeId: String): List[Edge] =
    outgoingIndex.getOrElse(nodeId, Nil)

  /**
   * Gets incoming edges to a node.
   *
   * @param nodeId The ID of the target node
   * @return All edges pointing to the specified node
   */
  def getIncomingEdges(nodeId: String): List[Edge] =
    incomingIndex.getOrElse(nodeId, Nil)

  /**
   * Gets all edges connected to a node (both incoming and outgoing), in edge-list order; a self-loop comes once.
   *
   * @param nodeId The ID of the node
   * @return All edges where the node is either source or target
   */
  def getConnectedEdges(nodeId: String): List[Edge] =
    connectedIndex.getOrElse(nodeId, Nil)

  /**
   * Gets neighbor nodes (both incoming and outgoing).
   *
   * @param nodeId The ID of the node
   * @return All nodes directly connected to the specified node
   */
  def getNeighbors(nodeId: String): Set[Node] = {
    val neighborIds = getConnectedEdges(nodeId).flatMap { e =>
      if (e.source == nodeId) Some(e.target)
      else if (e.target == nodeId) Some(e.source)
      else None
    }.toSet
    neighborIds.flatMap(nodes.get)
  }

  /**
   * Checks if a node exists in the graph.
   *
   * @param nodeId The ID of the node to check
   * @return True if a node with the given ID exists
   */
  def hasNode(nodeId: String): Boolean = nodes.contains(nodeId)

  /**
   * Checks if an edge exists between two nodes.
   *
   * @param source The source node ID
   * @param target The target node ID
   * @param relationship Optional relationship type filter
   * @return True if a matching edge exists
   */
  def hasEdge(source: String, target: String, relationship: Option[String] = None): Boolean =
    relationship match {
      case Some(rel) => getOutgoingEdges(source).exists(e => e.target == target && e.relationship == rel)
      case None      => getOutgoingEdges(source).exists(_.target == target)
    }

  /**
   * Finds nodes by label.
   *
   * @param label The label to match (e.g., "Person")
   * @return All nodes with the given label
   */
  def findNodesByLabel(label: String): List[Node] =
    nodes.values.filter(_.label == label).toList

  /**
   * Finds nodes by property value.
   * Compares against the JSON string representation of the value.
   */
  def findNodesByProperty(key: String, value: String): List[Node] =
    nodes.values.filter { node =>
      node.properties.get(key).exists { v =>
        v match {
          case ujson.Str(s) => s == value
          case other        => other.toString == value
        }
      }
    }.toList
}

object Graph {

  /** Creates an empty graph with no nodes or edges. */
  def empty: Graph = Graph(Map.empty, List.empty)

  /** `later` combined into `first`, which share a key: `first`'s position, the properties merged with `later`'s winning. */
  private def combine(first: Edge, later: Edge): Edge = first.copy(properties = first.properties ++ later.properties)

  /**
   * One edge per [[Edge.key]], in first-seen order, repeats combined as [[Graph.addEdge]] combines them. Linear in the
   * number of edges.
   */
  private[knowledgegraph] def distinctEdges(edges: Seq[Edge]): List[Edge] = {
    val byKey = scala.collection.mutable.LinkedHashMap.empty[(String, String, String), Edge]
    edges.foreach { e =>
      byKey.updateWith(e.key) {
        case Some(first) => Some(combine(first, e))
        case None        => Some(e)
      }
    }
    byKey.values.toList
  }
}
