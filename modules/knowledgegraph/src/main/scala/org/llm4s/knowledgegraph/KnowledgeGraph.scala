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

  /**
   * The edges leaving, entering and touching each node, built in one pass over [[edges]] the first time a lookup
   * needs it (#2976), so [[getOutgoingEdges]], [[getIncomingEdges]], [[getConnectedEdges]], [[getNeighbors]] and
   * [[hasEdge]] cost the node's degree rather than a scan of every edge. Not part of the graph's value: equality,
   * `hashCode`, `copy` and serialisation see only `nodes` and `edges`, and a deserialised graph builds it again.
   */
  @transient private lazy val adjacency: Graph.Adjacency = Graph.Adjacency.of(edges)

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
   * Gets outgoing edges from a node.
   *
   * @param nodeId The ID of the source node
   * @return All edges originating from the specified node, in the order of [[edges]]
   */
  def getOutgoingEdges(nodeId: String): List[Edge] =
    adjacency.out.getOrElse(nodeId, Nil)

  /**
   * Gets incoming edges to a node.
   *
   * @param nodeId The ID of the target node
   * @return All edges pointing to the specified node, in the order of [[edges]]
   */
  def getIncomingEdges(nodeId: String): List[Edge] =
    adjacency.in.getOrElse(nodeId, Nil)

  /**
   * Gets all edges connected to a node (both incoming and outgoing).
   *
   * @param nodeId The ID of the node
   * @return All edges where the node is either source or target, each once, in the order of [[edges]]
   */
  def getConnectedEdges(nodeId: String): List[Edge] =
    adjacency.connected.getOrElse(nodeId, Nil)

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

  /** The edges leaving, entering and touching each node, each list in the order of `Graph.edges` (#2976). */
  final private case class Adjacency(
    out: Map[String, List[Edge]],
    in: Map[String, List[Edge]],
    connected: Map[String, List[Edge]]
  )

  private object Adjacency {

    /** One pass over `edges`; a self-loop is listed once among its node's connected edges, as the scan listed it. */
    def of(edges: List[Edge]): Adjacency = {
      import scala.collection.mutable
      val out       = mutable.HashMap.empty[String, mutable.ListBuffer[Edge]]
      val in        = mutable.HashMap.empty[String, mutable.ListBuffer[Edge]]
      val connected = mutable.HashMap.empty[String, mutable.ListBuffer[Edge]]
      def add(index: mutable.HashMap[String, mutable.ListBuffer[Edge]], id: String, e: Edge): Unit =
        index.getOrElseUpdate(id, mutable.ListBuffer.empty) += e
      edges.foreach { e =>
        add(out, e.source, e)
        add(in, e.target, e)
        add(connected, e.source, e)
        if (e.target != e.source) add(connected, e.target, e)
      }
      def frozen(index: mutable.HashMap[String, mutable.ListBuffer[Edge]]): Map[String, List[Edge]] =
        index.iterator.map { case (id, es) => id -> es.toList }.toMap
      Adjacency(frozen(out), frozen(in), frozen(connected))
    }
  }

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
