package org.llm4s.knowledgegraph.storage

import org.llm4s.knowledgegraph.{ Edge, Graph, Node }
import org.llm4s.types.Result

/**
 * Represents the direction of graph traversal.
 */
sealed trait Direction
object Direction {
  case object Outgoing extends Direction
  case object Incoming extends Direction
  case object Both     extends Direction
}

/**
 * Configuration for graph traversal operations.
 *
 * @param maxDepth Maximum number of hops/edges to traverse from the start node (inclusive)
 * @param direction Direction of traversal (Outgoing, Incoming, Both). Controls whether traversal follows outgoing, incoming, or all edges from each node.
 * @param visitedNodeIds Optional set of already-visited nodes to exclude
 *
 * Build one with `TraversalConfig(...)` and named arguments, and change it with the `with*` setters; the constructor
 * and `copy` are private, so a new field never breaks callers (#2982).
 */
final case class TraversalConfig private (
  maxDepth: Int,
  direction: Direction,
  visitedNodeIds: Set[String]
) {
  def withMaxDepth(maxDepth: Int): TraversalConfig                     = copy(maxDepth = maxDepth)
  def withDirection(direction: Direction): TraversalConfig             = copy(direction = direction)
  def withVisitedNodeIds(visitedNodeIds: Set[String]): TraversalConfig = copy(visitedNodeIds = visitedNodeIds)
}

object TraversalConfig {

  /** Creates a [[TraversalConfig]]. Named arguments are the supported way to construct one. */
  def apply(
    maxDepth: Int = Int.MaxValue,
    direction: Direction = Direction.Both,
    visitedNodeIds: Set[String] = Set.empty
  ): TraversalConfig = new TraversalConfig(maxDepth, direction, visitedNodeIds)
}

/**
 * Filter criteria for graph queries.
 *
 * @param nodeLabel Optional filter by node label
 * @param relationshipType Optional filter by relationship type; an empty or whitespace-only one is a `Left`
 * @param propertyKey Optional property name to filter by; given with `propertyValue` or not at all
 * @param propertyValue Optional property value to filter by (compared as string); given with `propertyKey` or not at all
 */
case class GraphFilter(
  nodeLabel: Option[String] = None,
  relationshipType: Option[String] = None,
  propertyKey: Option[String] = None,
  propertyValue: Option[String] = None
)

/**
 * Statistics about a graph.
 *
 * @param nodeCount Total number of nodes
 * @param edgeCount Total number of edges
 * @param averageDegree Average number of connections per node
 * @param densestNodeId Node with the most connections (if any)
 */
case class GraphStats(
  nodeCount: Long,
  edgeCount: Long,
  averageDegree: Double,
  densestNodeId: Option[String] = None
)

/**
 * Represents a pair of an edge with its target node during traversal.
 *
 * @param edge The edge traversed
 * @param node The target node
 */
case class EdgeNodePair(edge: Edge, node: Node)

/**
 * A relationship type as it appears between two node labels: `(sourceLabel)-[:relationship]->(targetLabel)`.
 */
final case class EdgePattern(sourceLabel: String, relationship: String, targetLabel: String)

/**
 * The vocabulary of a graph, as [[GraphStore.schema]] returns it (#3336).
 *
 * @param nodeLabels Distinct node labels, sorted, at most the `maxEntries` asked for
 * @param relationshipTypes Distinct relationship types, sorted, at most the `maxEntries` asked for
 * @param propertyKeys For each listed label, the property keys of one node with it, sorted, at most `maxEntries`
 * @param edgePatterns One example per listed relationship type, in the order of `relationshipTypes`
 * @param labelsTruncated Whether the graph has more labels than `nodeLabels` lists
 * @param relationshipTypesTruncated Whether the graph has more relationship types than `relationshipTypes` lists
 */
final case class GraphSchema(
  nodeLabels: Seq[String],
  relationshipTypes: Seq[String],
  propertyKeys: Map[String, Seq[String]],
  edgePatterns: Seq[EdgePattern],
  labelsTruncated: Boolean,
  relationshipTypesTruncated: Boolean
)

/**
 * One page of a paged read ([[GraphStore.queryPage]], [[GraphStore.loadPage]]): at most `limit` nodes, in node id order,
 * with their outgoing edges whose target is also in the result (#2976). An edge's target may be on another page, so a
 * page on its own may not pass `Graph.validate`; merging every page (`Graph.merge`) gives the whole result.
 *
 * @param graph The page's nodes and their outgoing edges
 * @param next The cursor for the next page, the id of this page's last node; `None` on the last page
 */
final case class GraphPage(graph: Graph, next: Option[String])

object GraphSchema {

  /** The schema of an empty graph. */
  val empty: GraphSchema = GraphSchema(Seq.empty, Seq.empty, Map.empty, Seq.empty, false, false)
}

/**
 * Abstract interface for persisting and querying Knowledge Graphs.
 *
 * Every implementation behaves the same way on the points below; `GraphStoreContract` (the knowledgegraph tests,
 * run against the in-memory, JSON and Neo4j stores) checks them (#2970):
 * - A relationship type is any string that is not empty or whitespace-only, spaces, hyphens, digits first and
 *   non-ASCII letters included (`"WORKS FOR"`, `"works-for"`, `"3D_PRINTS"`), and a property key any non-empty
 *   string. An [[upsertEdge]] with an empty or whitespace-only type, or a [[GraphFilter]] whose `relationshipType` is
 *   one, is a `Left` (#3334).
 * - An edge is identified by its `Edge.key`, `(source, target, relationship)`, compared exactly, as in `Graph` and
 *   provenance (#2977). Between two nodes there is at most one edge of each relationship type and direction; edges of
 *   different types between the same nodes are kept apart. [[upsertEdge]] replaces the edge with its key whole,
 *   properties included, and [[deleteEdge]] removes it. A self-loop (an edge from a node to itself) is an ordinary
 *   edge: [[getNeighbors]] returns it, once, in every direction.
 * - [[traverse]] is breadth-first: nodes come in order of depth, and by node id within one depth.
 * - [[stats]] counts each edge once; `averageDegree` is `2 * edgeCount / nodeCount`, and `densestNodeId` is the node
 *   with the most incident edges (a self-loop counts once), the smallest id on a tie.
 * - A [[GraphFilter]] with a `propertyKey` but no `propertyValue`, or the reverse, is a `Left`.
 * - A missing node is `Right(None)` from [[getNode]], `Right(Seq.empty)` from [[getNeighbors]] and [[traverse]], and
 *   a `Left` from [[upsertEdge]]; deleting a missing node or edge is `Right(())`.
 * - [[upsertAll]] writes a whole graph, combining repeated edges first; [[queryPage]] and [[loadPage]] page a read
 *   by node id, and their pages together equal the unpaged read (#2976).
 * - [[findByName]] finds the same nodes, in the same order, in every store (#2985).
 * - A node's or edge's [[org.llm4s.knowledgegraph.DocumentProvenance.SourcesKey]] property reads back as written, and
 *   [[removeDocument]] removes a document by it: an element whose last source goes is deleted (#2979).
 * - Implementations are thread-safe or document that they are not.
 *
 * This trait is designed to be engine-agnostic, allowing implementations
 * for various graph databases (Neo4j, TinkerPop, SPARQL, etc.) while
 * maintaining a consistent interface.
 *
 * @example
 * {{{
 * val store: GraphStore = new InMemoryGraphStore()
 * for {
 *   _ <- store.upsertNode(Node("alice", "Person", Map("name" -> ujson.Str("Alice"))))
 *   _ <- store.upsertNode(Node("acme", "Organization"))
 *   _ <- store.upsertEdge(Edge("alice", "acme", "WORKS_FOR"))
 *   neighbors <- store.getNeighbors("alice")
 * } yield neighbors
 * }}}
 */
trait GraphStore {

  /**
   * Writes a whole graph: every node as [[upsertNode]] writes it, then every edge as [[upsertEdge]] writes it (#2976).
   * Repeated edges with one [[org.llm4s.knowledgegraph.Edge.key]] are combined first, as `Graph.merge` combines them
   * (the later properties win); the combined edge then replaces the stored one whole. An edge's ends may be nodes of
   * `graph` or nodes already in the store; an edge to a node in neither, or whose relationship type is empty or
   * whitespace-only, is a `Left`.
   *
   * This default checks every relationship type and every end it can, then writes one element at a time, so a store
   * failure part way through leaves the writes before it in the store. [[InMemoryGraphStore]], [[JsonGraphStore]] and
   * `Neo4jGraphStore` override it to write all or nothing: one atomic update, one file write, one transaction.
   *
   * @param graph The nodes and edges to write
   * @return Right(()) when everything was written, Left(error) otherwise
   */
  def upsertAll(graph: Graph): Result[Unit] = {
    val edges = Graph.distinctEdges(graph.edges)
    def each[A](items: Iterable[A])(f: A => Result[Unit]): Result[Unit] =
      items.foldLeft[Result[Unit]](Right(()))((acc, a) => acc.flatMap(_ => f(a)))
    val outside = edges.iterator.flatMap(e => Iterator(e.source, e.target)).filterNot(graph.nodes.contains).toSet
    for {
      _ <- each(edges)(e => GraphTraversal.checkRelationshipType(e.relationship))
      missing <- outside.toVector.sorted.foldLeft[Result[Vector[String]]](Right(Vector.empty)) { (acc, id) =>
        acc.flatMap(found => getNode(id).map(n => if (n.isEmpty) found :+ id else found))
      }
      _ <- GraphTraversal.checkEndpoints(missing)
      _ <- each(graph.nodes.values.toVector.sortBy(_.id))(upsertNode)
      _ <- each(edges)(upsertEdge)
    } yield ()
  }

  /**
   * Inserts or updates a node in the graph.
   * If the node ID already exists, the existing node is replaced.
   *
   * @param node The node to upsert
   * @return Right(()) on success, Left(error) on failure
   */
  def upsertNode(node: Node): Result[Unit]

  /**
   * Inserts or updates an edge in the graph.
   * Both source and target nodes must exist.
   * If an edge with the same source, target, and relationship already exists, it is replaced, properties included: a
   * property the new edge leaves out is gone (unlike `Graph.addEdge`, which merges them).
   *
   * @param edge The edge to upsert
   * @return Right(()) on success, Left(error) if source or target nodes don't exist, or the relationship type is
   *         empty or whitespace-only
   */
  def upsertEdge(edge: Edge): Result[Unit]

  /**
   * Retrieves a node by ID.
   *
   * @param id The node ID
   * @return Right(Some(node)) if found, Right(None) if not found, Left(error) on failure
   */
  def getNode(id: String): Result[Option[Node]]

  /**
   * Retrieves neighboring nodes and their connecting edges.
   *
   * @param nodeId The ID of the node
   * @param direction The direction of traversal (Outgoing, Incoming, Both)
   * @return Right(Seq of (edge, neighbor node)) on success, Left(error) on failure
   */
  def getNeighbors(nodeId: String, direction: Direction = Direction.Both): Result[Seq[EdgeNodePair]]

  /**
   * Queries the graph based on filter criteria.
   * Returns a subgraph matching the filter conditions.
   *
   * A property filter needs both `propertyKey` and `propertyValue`: one without the other is a `Left`.
   *
   * @param filter The filter criteria
   * @return Right(subgraph) on success, Left(error) on failure
   */
  def query(filter: GraphFilter): Result[Graph]

  /**
   * One page of [[query]]'s result (#2976): the matching nodes with an id after `after` (all of them when `None`), in
   * id order, at most `limit` of them, with their outgoing edges whose target also matches. Pass each page's
   * [[GraphPage.next]] as the next call's `after` until it is `None`; together the pages hold exactly what [[query]]
   * returns, provided the store does not change in between.
   *
   * This default runs [[query]] and cuts the page from it, which costs nothing more for a store that already holds the
   * graph in memory. `Neo4jGraphStore` overrides it with bounded reads.
   *
   * @param filter The filter criteria, checked as [[query]] checks them
   * @param limit The most nodes the page holds; at least 1
   * @param after The cursor from the previous page, or `None` for the first
   * @return Right(page) on success, Left(error) when `limit` is below 1, the filter is invalid or the store fails
   */
  def queryPage(filter: GraphFilter, limit: Int, after: Option[String] = None): Result[GraphPage] =
    GraphTraversal.checkPageLimit(limit).flatMap(_ => query(filter).map(GraphTraversal.page(_, limit, after)))

  /**
   * One page of the whole graph, as [[queryPage]] pages a query with no filter: read a large store a page at a time
   * rather than with [[loadAll]] (#2976).
   *
   * @param limit The most nodes the page holds; at least 1
   * @param after The cursor from the previous page, or `None` for the first
   */
  def loadPage(limit: Int, after: Option[String] = None): Result[GraphPage] = queryPage(GraphFilter(), limit, after)

  /**
   * Finds nodes by name (#2985). A node matches a name when its own name has all the words of it, in any case and any
   * order: "corp acme" finds "Acme Corp".
   *
   * - A word is a run of letters, marks and digits, and everything else separates words, so "node" finds "Node.js".
   *   Only the first 200 characters of a word count.
   * - A node's name is its `name` and `title` properties together, when they are strings, with the keys in any case. A
   *   node with no word in either is found by its id.
   * - Accents count: "Cafe" does not find "Café". The composed and the decomposed form of "é" are the same.
   * - The nodes with the fewest different words in their name come first, then by id.
   * - A name without words, such as "???", finds nothing.
   *
   * This default reads the whole graph with [[loadPage]], once for all the names, and keeps the best `limit` nodes of
   * each, so ask for several names in one lookup. Its time grows with the graph. On a store that keeps the default
   * [[queryPage]] too, every page runs the full [[query]], which costs the number of pages times the size of the graph:
   * such a store should override this method.
   *
   * @param lookup The names, and the most nodes to return for each
   * @return Right(one list of nodes per name, in the order of the names) on success, Left(error) when the limit is
   *         below 1 or the store fails
   */
  def findByName(lookup: NameLookup): Result[Seq[Seq[Node]]] = {
    // A loop, not recursion through flatMap: a graph may have any number of pages
    @scala.annotation.tailrec
    def scan(after: Option[String], search: NameSearch.Search): Result[Seq[Seq[Node]]] =
      loadPage(NameSearch.ScanPageSize, after) match {
        case Left(e) => Left(e)
        case Right(page) =>
          val next = search.in(page.graph.nodes.valuesIterator)
          page.next match {
            case None    => Right(next.result)
            case Some(c) => scan(Some(c), next)
          }
      }
    NameSearch.start(lookup).flatMap(s => if (s.matchesNothing) Right(s.result) else scan(None, s))
  }

  /**
   * Traverses the graph starting from a node using BFS.
   * Nodes come in order of depth, and by node id within one depth, so every implementation returns the same sequence.
   *
   * Missing start node: should return Right(Seq.empty) not an error,
   * since traversal of a non-existent node yields no nodes.
   *
   * @param startId The ID of the starting node
   * @param config Traversal configuration (depth, direction, visited set). The direction parameter controls whether traversal follows outgoing, incoming, or all edges from each node.
   * @return Right(Seq of traversed nodes) on success, Left(error) on critical failure
   */
  def traverse(startId: String, config: TraversalConfig = TraversalConfig()): Result[Seq[Node]]

  /**
   * Deletes a node and all its connected edges.
   *
   * @param id The node ID to delete
   * @return Right(()) on success or if node doesn't exist, Left(error) on failure
   */
  def deleteNode(id: String): Result[Unit]

  /**
   * Deletes the edge with this source, target, and relationship; other edges between the same nodes are kept.
   *
   * @param source The source node ID
   * @param target The target node ID
   * @param relationship The relationship type
   * @return Right(()) on success or if edge doesn't exist, Left(error) on failure
   */
  def deleteEdge(source: String, target: String, relationship: String): Result[Unit]

  /**
   * Loads the entire graph.
   *
   * A store backed by a database reads everything into memory: page through it with [[loadPage]] instead, and
   * describe it with [[schema]] and [[stats]].
   *
   * @return Right(graph) on success, Left(error) on failure
   */
  def loadAll(): Result[Graph]

  /**
   * Computes statistics about the graph.
   *
   * @return Right(stats) on success, Left(error) on failure
   */
  def stats(): Result[GraphStats]

  /**
   * The graph's vocabulary, for a prompt that describes the graph (#3336): its distinct node labels and relationship
   * types, sorted, at most `maxEntries` of each, with the property keys of one node of each listed label and one
   * [[EdgePattern]] per listed relationship type. A relationship whose ends are not both in the store is not counted.
   *
   * This default loads the whole graph with [[loadAll]], which costs nothing more for a store that already holds the
   * graph in memory ([[InMemoryGraphStore]], [[JsonGraphStore]]). A store backed by a database should override it
   * with bounded reads, as `Neo4jGraphStore` does.
   *
   * @param maxEntries The most labels, relationship types, and property keys per label to return; at least 1
   * @return Right(schema) on success, Left(error) when `maxEntries` is below 1 or the store fails
   */
  def schema(maxEntries: Int): Result[GraphSchema] =
    GraphTraversal.checkSchemaLimit(maxEntries).flatMap(_ => loadAll().map(GraphTraversal.schema(_, maxEntries)))

  /**
   * Removes a document by the provenance its elements record (#2979): every node and edge whose
   * `DocumentProvenance.SourcesKey` lists `documentId` loses it, and an element it was the
   * last source of is deleted. Deleting a node deletes the edges it ends, as [[deleteNode]] does. An element with no
   * recorded provenance is never touched, and a kept element's properties stay as they are: provenance is recorded
   * per element, not per property.
   *
   * This default reads the graph a page at a time with [[loadPage]], then deletes edges, rewrites the kept elements
   * with one [[upsertAll]] and deletes nodes, so a store failure part way through leaves the steps before it done.
   * [[InMemoryGraphStore]] and [[JsonGraphStore]] override it to remove all or nothing.
   *
   * @param documentId The id of the document, its `DocumentSource.id`; a blank one is a `Left`
   * @return What was deleted and what was kept; empty when the store holds nothing from the document
   */
  def removeDocument(documentId: String): Result[DocumentRemoval] = {
    // A loop, not recursion through flatMap: a graph may have any number of pages
    @scala.annotation.tailrec
    def scan(after: Option[String], acc: DocumentRemovals.Plan): Result[DocumentRemovals.Plan] =
      loadPage(DocumentRemovals.ScanPageSize, after) match {
        case Left(e) => Left(e)
        case Right(page) =>
          val next = acc ++ DocumentRemovals.plan(page.graph.nodes.values, page.graph.edges, documentId)
          page.next match {
            case None    => Right(next)
            case Some(c) => scan(Some(c), next)
          }
      }
    def each[A](items: Iterable[A])(f: A => Result[Unit]): Result[Unit] =
      items.foldLeft[Result[Unit]](Right(()))((acc, a) => acc.flatMap(_ => f(a)))
    for {
      _     <- DocumentRemovals.checkId(documentId)
      found <- scan(None, DocumentRemovals.empty)
      plan = found.resolved
      _ <- each(plan.deleteEdges)(e => deleteEdge(e.source, e.target, e.relationship))
      _ <-
        if (plan.keepNodes.isEmpty && plan.keepEdges.isEmpty) Right(())
        else upsertAll(Graph(plan.keepNodes.map(n => n.id -> n).toMap, plan.keepEdges.toList))
      _ <- each(plan.deleteNodes)(deleteNode)
    } yield plan.report(documentId)
  }
}
