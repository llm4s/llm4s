package org.llm4s.knowledgegraph.storage

import org.llm4s.error.ProcessingError
import org.llm4s.knowledgegraph.{ Edge, Graph, Node }
import org.llm4s.types.Result

/** Graph traversal algorithms for the knowledge-graph storage layer. */
private[knowledgegraph] object GraphTraversal {

  import scala.annotation.tailrec

  /**
   * Breadth-first traversal, one level at a time, in the order [[GraphStore.traverse]] promises: by depth, and by
   * node id within a depth (#2970). Nodes in `visitedNodeIds` are skipped rather than traversed through; the start
   * node, when it exists and is not in that set, comes first at depth 0.
   */
  def bfs(
    startId: String,
    config: TraversalConfig
  )(
    getNode: String => Result[Option[Node]],
    getNeighborIds: (String, Direction) => Result[Seq[String]]
  ): Result[Seq[Node]] =
    if (config.visitedNodeIds.contains(startId)) Right(Seq.empty)
    else
      getNode(startId).flatMap {
        case None => Right(Seq.empty)
        case Some(start) =>
          def neighbourIds(level: Vector[Node], seen: Set[String]): Result[Vector[String]] =
            level
              .foldLeft[Result[Set[String]]](Right(Set.empty)) { (acc, n) =>
                acc.flatMap(ids => getNeighborIds(n.id, config.direction).map(ids ++ _))
              }
              .map(ids => ids.filterNot(id => seen.contains(id) || config.visitedNodeIds.contains(id)).toVector.sorted)

          def nodes(ids: Vector[String]): Result[Vector[Node]] =
            ids.foldLeft[Result[Vector[Node]]](Right(Vector.empty)) { (acc, id) =>
              acc.flatMap(found => getNode(id).map(found ++ _))
            }

          @tailrec
          def loop(level: Vector[Node], depth: Int, seen: Set[String], acc: Vector[Node]): Result[Vector[Node]] =
            if (level.isEmpty || depth >= config.maxDepth) Right(acc)
            else
              neighbourIds(level, seen).flatMap(ids => nodes(ids).map(ids -> _)) match {
                case Left(err)          => Left(err)
                case Right((ids, next)) => loop(next, depth + 1, seen ++ ids, acc ++ next)
              }

          loop(Vector(start), 0, Set(startId), Vector(start)).map(_.toSeq)
      }

  /**
   * The relationship type check every store applies to an edge it writes and to a filter's `relationshipType`: an
   * empty or whitespace-only type is a `Left` (#3334). Neo4j cannot store an empty relationship type, and a blank one
   * names nothing a reader could ask for, so no store accepts either.
   */
  def checkRelationshipType(relationship: String): Result[Unit] =
    if (relationship.trim.isEmpty)
      Left(
        ProcessingError(
          "graph-relationship-type",
          s"A relationship type must not be empty or whitespace-only, got '$relationship'"
        )
      )
    else Right(())

  /**
   * The checks a whole graph handed to a store passes (`JsonGraphStore.save`, `InMemoryGraphStore.fromGraph`): every
   * edge's endpoints exist (`Graph.validate`) and its relationship type passes [[checkRelationshipType]].
   */
  def checkGraph(graph: Graph): Result[Unit] =
    graph
      .validate()
      .flatMap(_ =>
        graph.edges.foldLeft[Result[Unit]](Right(()))((acc, e) =>
          acc.flatMap(_ => checkRelationshipType(e.relationship))
        )
      )

  /**
   * The checks every store applies to a [[GraphFilter]]: [[checkPropertyFilter]], and [[checkRelationshipType]] on a
   * given `relationshipType` (#2970, #3334).
   */
  def checkFilter(filter: GraphFilter): Result[Unit] =
    for {
      _ <- checkPropertyFilter(filter)
      _ <- filter.relationshipType.fold[Result[Unit]](Right(()))(checkRelationshipType)
    } yield ()

  /**
   * The half-specified property filter check every store applies: a `propertyKey` without a `propertyValue`, or the
   * reverse, is a `Left` rather than a filter that is silently ignored (#2970).
   */
  def checkPropertyFilter(filter: GraphFilter): Result[Unit] =
    (filter.propertyKey, filter.propertyValue) match {
      case (Some(_), None) | (None, Some(_)) =>
        Left(
          ProcessingError(
            "graph-filter",
            "GraphFilter.propertyKey and propertyValue must be given together: one without the other filters nothing"
          )
        )
      case _ => Right(())
    }

  /**
   * Node count, edge count, average degree `2E/V` and the node with the most incident edges (a self-loop counts
   * once), ties going to the smallest id: the figures [[GraphStore.stats]] promises (#2970).
   */
  def stats(graph: Graph): GraphStats = {
    val nodeCount = graph.nodes.size.toLong
    val edgeCount = graph.edges.size.toLong
    val avgDegree = if (nodeCount > 0) (edgeCount * 2.0) / nodeCount else 0.0
    val degree = graph.edges.foldLeft(Map.empty[String, Int]) { (m, e) =>
      val withSource = m.updated(e.source, m.getOrElse(e.source, 0) + 1)
      if (e.target == e.source) withSource else withSource.updated(e.target, withSource.getOrElse(e.target, 0) + 1)
    }
    val densestNodeId = graph.nodes.keys.toVector.sorted.maxByOption(id => degree.getOrElse(id, 0))
    GraphStats(nodeCount, edgeCount, avgDegree, densestNodeId)
  }

  /**
   * The ends [[GraphStore.upsertAll]] found in neither the batch nor the store: a `Left` naming up to five of them when
   * there are any.
   */
  def checkEndpoints(missing: Seq[String]): Result[Unit] =
    if (missing.isEmpty) Right(())
    else
      Left(
        ProcessingError(
          "graph-upsert-all",
          s"${missing.size} edge end(s) are in neither the graph nor the store: " +
            missing.take(5).map(id => s"'$id'").mkString(", ") + (if (missing.size > 5) ", ..." else "")
        )
      )

  /**
   * `graph` with `batch` written into it as [[GraphStore.upsertAll]] writes it: `batch`'s nodes replace those with
   * their ids, its edges (repeats combined) replace those with their keys, appended in order, and every edge of `batch`
   * must have both ends in the result. Linear in the sizes of both graphs.
   */
  def upserted(graph: Graph, batch: Graph): Result[Graph] = {
    val edges = Graph.distinctEdges(batch.edges)
    val nodes = graph.nodes ++ batch.nodes
    for {
      _ <- edges.foldLeft[Result[Unit]](Right(()))((acc, e) => acc.flatMap(_ => checkRelationshipType(e.relationship)))
      _ <- checkEndpoints(
        edges.iterator.flatMap(e => Iterator(e.source, e.target)).filterNot(nodes.contains).toVector.distinct.sorted
      )
    } yield {
      val keys = edges.iterator.map(_.key).toSet
      Graph(nodes, graph.edges.filterNot(e => keys.contains(e.key)) ++ edges)
    }
  }

  /** Whether `node` passes `filter`'s label and property conditions, compared as [[GraphStore.query]] compares them. */
  def matches(node: Node, filter: GraphFilter): Boolean =
    filter.nodeLabel.forall(_ == node.label) &&
      filter.propertyKey.zip(filter.propertyValue).forall { case (key, value) =>
        node.properties.get(key).exists {
          case ujson.Str(s) => s == value
          case other        => other.toString == value
        }
      }

  /**
   * [[GraphStore.query]] over a graph held in memory: the nodes that pass [[matches]], and the edges between two of
   * them of the filter's relationship type, if it has one. The filter must already have passed [[checkFilter]].
   */
  def filtered(graph: Graph, filter: GraphFilter): Graph = {
    val nodes = graph.nodes.filter { case (_, n) => matches(n, filter) }
    val edges = graph.edges.filter { e =>
      filter.relationshipType.forall(_ == e.relationship) && nodes.contains(e.source) && nodes.contains(e.target)
    }
    Graph(nodes, edges)
  }

  /** A page holds at least one node. */
  def checkPageLimit(limit: Int): Result[Unit] =
    if (limit >= 1) Right(())
    else Left(ProcessingError("graph-page", s"A page limit must be at least 1, was $limit"))

  /**
   * The page of `result` (a [[GraphStore.query]] result) after `after`: at most `limit` nodes by id, with their
   * outgoing edges, and the next cursor when nodes remain.
   */
  def page(result: Graph, limit: Int, after: Option[String]): GraphPage = {
    val ids  = result.nodes.keys.iterator.filter(id => after.forall(id > _)).toVector.sorted
    val kept = ids.take(limit)
    val set  = kept.toSet
    GraphPage(
      Graph(kept.iterator.map(id => id -> result.nodes(id)).toMap, result.edges.filter(e => set.contains(e.source))),
      if (ids.size > limit) kept.lastOption else None
    )
  }

  /** The ids of the nodes one step from `id` along `edges`, the edges incident to it in `direction`. */
  def otherEnds(id: String, direction: Direction, edges: Seq[Edge]): Seq[String] =
    edges.map { e =>
      direction match {
        case Direction.Outgoing => e.target
        case Direction.Incoming => e.source
        case Direction.Both     => if (e.source == id) e.target else e.source
      }
    }

  /** [[GraphStore.schema]] needs room for at least one entry. */
  def checkSchemaLimit(maxEntries: Int): Result[Unit] =
    if (maxEntries >= 1) Right(())
    else Left(ProcessingError("graph-schema", s"maxEntries must be at least 1, was $maxEntries"))

  /**
   * [[GraphStore.schema]] of a graph held in memory. The sample node of a label is its smallest id, and the example
   * edge of a type the smallest (source, target) pair whose ends are both in the graph.
   */
  def schema(graph: Graph, maxEntries: Int): GraphSchema = {
    val byLabel   = graph.nodes.values.groupBy(_.label)
    val allLabels = byLabel.keys.toVector.sorted
    val labels    = allLabels.take(maxEntries)
    val propertyKeys = labels.map { label =>
      label -> byLabel(label).minBy(_.id).properties.keys.toVector.sorted.take(maxEntries)
    }.toMap
    val byType = graph.edges
      .filter(e => graph.nodes.contains(e.source) && graph.nodes.contains(e.target))
      .groupBy(_.relationship)
    val allTypes = byType.keys.toVector.sorted
    val types    = allTypes.take(maxEntries)
    val patterns = types.map { relationship =>
      val e = byType(relationship).minBy(e => (e.source, e.target))
      EdgePattern(graph.nodes(e.source).label, relationship, graph.nodes(e.target).label)
    }
    GraphSchema(
      labels,
      types,
      propertyKeys,
      patterns,
      labelsTruncated = allLabels.size > maxEntries,
      relationshipTypesTruncated = allTypes.size > maxEntries
    )
  }
}
