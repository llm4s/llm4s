package org.llm4s.knowledgegraph.storage

import org.llm4s.knowledgegraph.{ Edge, Graph, Node }
import org.llm4s.types.Result
import org.llm4s.error.ProcessingError
import java.util.concurrent.atomic.AtomicReference
import scala.annotation.tailrec
import scala.collection.immutable.{ HashMap, TreeMap }

/**
 * In-memory implementation of GraphStore using atomic references for thread-safe updates.
 *
 * Thread-safety: This implementation is thread-safe via CAS (Compare-And-Swap) atomic operations.
 * All mutations use linearizable atomic updates to ensure consistency under concurrent access.
 *
 * Performance: Optimal for testing and small to medium graphs (<100k nodes).
 * Not suitable for graphs requiring persistence.
 *
 * @example
 * {{{
 * val store = new InMemoryGraphStore()
 * for {
 *   _ <- store.upsertNode(Node("n1", "Person", Map("name" -> ujson.Str("Alice"))))
 *   _ <- store.upsertNode(Node("n2", "Organization", Map("name" -> ujson.Str("Acme"))))
 *   _ <- store.upsertEdge(Edge("n1", "n2", "WORKS_FOR"))
 *   stats <- store.stats()
 * } yield stats // GraphStats(nodeCount=2, edgeCount=1, ...)
 * }}}
 *
 * @param initialGraph Optional initial graph state (defaults to empty). Repeated edges with one [[Edge.key]] are
 *                     collapsed as `Graph.merge` collapses them (#2977); nothing else is checked, so prefer
 *                     [[InMemoryGraphStore.fromGraph]], which also refuses an edge to a missing node.
 */
class InMemoryGraphStore(initialGraph: Graph = Graph.empty) extends GraphStore {
  // Thread-safe state management via atomic reference. The state indexes edges by key and by node (#2976), so a
  // write or a neighbour lookup costs what it touches rather than a scan of every edge.
  private val stateRef = new AtomicReference[StoreState](StoreState.of(initialGraph))

  override def upsertNode(node: Node): Result[Unit] =
    atomicUpdate(state => Right(state.withNode(node))).map(_ => ())

  override def upsertEdge(edge: Edge): Result[Unit] = {
    val updated = GraphTraversal
      .checkRelationshipType(edge.relationship)
      .flatMap(_ =>
        atomicUpdate { state =>
          // CAS correctness: re-check node existence on every retry
          if (!state.nodes.contains(edge.source) || !state.nodes.contains(edge.target)) {
            Left(ProcessingError("validation", "source or target node does not exist"))
          } else {
            // Upsert semantics: the edge with the same source, target and relationship is replaced, and the new one
            // goes last in the edge order, as removing it and appending did
            Right(state.withEdge(edge))
          }
        }
      )
    updated.map(_ => ())
  }

  /**
   * Writes `graph` in one atomic update (#2976): checked first, as [[GraphStore.upsertAll]] describes, and on a `Left`
   * the store is unchanged. The result, edge order included, is what single upserts of each node and then each edge
   * leave.
   */
  override def upsertAll(graph: Graph): Result[Unit] = {
    val edges = Graph.distinctEdges(graph.edges)
    atomicUpdate { state =>
      GraphTraversal
        .checkBatch(graph.nodes.keySet, edges)(id => Right(state.nodes.contains(id)))
        .map(_ => edges.foldLeft(state.copy(nodes = state.nodes ++ graph.nodes))(_.withEdge(_)))
    }.map(_ => ())
  }

  override def getNode(id: String): Result[Option[Node]] =
    Right(stateRef.get().nodes.get(id))

  override def getNeighbors(nodeId: String, direction: Direction = Direction.Both): Result[Seq[EdgeNodePair]] = {
    val state = stateRef.get()

    if (!state.nodes.contains(nodeId)) {
      Right(Seq.empty)
    } else {
      val pairs = state.edgesOf(nodeId, direction).flatMap { edge =>
        val neighborId = if (edge.source == nodeId) edge.target else edge.source
        state.nodes.get(neighborId).map(node => EdgeNodePair(edge, node))
      }

      Right(pairs)
    }
  }

  override def query(filter: GraphFilter): Result[Graph] = GraphTraversal.checkFilter(filter).map { _ =>
    val graph = stateRef.get().graph

    // Apply label filter
    val nodesByLabel = filter.nodeLabel match {
      case Some(label) =>
        graph.findNodesByLabel(label).map(n => n.id -> n).toMap
      case None => graph.nodes
    }

    // Apply property filter
    val nodesByProperty = (filter.propertyKey, filter.propertyValue) match {
      case (Some(key), Some(value)) =>
        graph
          .findNodesByProperty(key, value)
          .map(n => n.id -> n)
          .toMap
          .view
          .filterKeys(nodesByLabel.contains)
          .toMap
      case _ => nodesByLabel
    }

    // Filter edges by relationship type and node membership
    val filteredEdges = filter.relationshipType match {
      case Some(rel) =>
        graph.edges.filter { e =>
          e.relationship == rel &&
          nodesByProperty.contains(e.source) &&
          nodesByProperty.contains(e.target)
        }
      case None =>
        graph.edges.filter { e =>
          nodesByProperty.contains(e.source) &&
          nodesByProperty.contains(e.target)
        }
    }

    Graph(nodesByProperty, filteredEdges)
  }

  override def traverse(startId: String, config: TraversalConfig = TraversalConfig()): Result[Seq[Node]] = {
    val state = stateRef.get()

    GraphTraversal.bfs(startId, config)(
      nodeId => Right(state.nodes.get(nodeId)),
      (currentNodeId, direction) => {
        val nextIds = state.edgesOf(currentNodeId, direction).flatMap { edge =>
          val targetId = direction match {
            case Direction.Outgoing => edge.target
            case Direction.Incoming => edge.source
            case Direction.Both =>
              if (edge.source == currentNodeId) edge.target else edge.source
          }
          state.nodes.get(targetId).map(_.id)
        }

        Right(nextIds)
      }
    )
  }

  override def deleteNode(id: String): Result[Unit] =
    atomicUpdate(state => Right(state.withoutNode(id))).map(_ => ())

  override def deleteEdge(source: String, target: String, relationship: String): Result[Unit] =
    atomicUpdate(state => Right(state.withoutEdge((source, target, relationship)))).map(_ => ())

  override def loadAll(): Result[Graph] =
    Right(stateRef.get().graph)

  override def stats(): Result[GraphStats] =
    Right(GraphTraversal.stats(stateRef.get().graph))

  /**
   * Atomically updates the graph state using Compare-And-Swap.
   * Ensures linearizable consistency for concurrent access.
   *
   * @param fn Function to apply to current state
   * @return Updated state or error
   */
  @tailrec
  private def atomicUpdate(fn: StoreState => Result[StoreState]): Result[StoreState] = {
    val current = stateRef.get()
    fn(current) match {
      case Left(err) => Left(err)
      case Right(next) =>
        if (stateRef.compareAndSet(current, next)) Right(next)
        else atomicUpdate(fn) // lost the CAS race — retry with fresh snapshot
    }
  }

  /**
   * Returns current graph snapshot.
   * Safe for concurrent reads due to immutability.
   */
  def snapshot(): Graph = stateRef.get().graph
}

object InMemoryGraphStore {

  /**
   * A store holding `graph`, checked as `JsonGraphStore.save` checks a graph (#2977): an edge to a missing node, or
   * one whose relationship type is empty or whitespace-only, is a `Left`. Repeated edges with one [[Edge.key]] are
   * collapsed as `Graph.merge` collapses them.
   */
  def fromGraph(graph: Graph): Result[InMemoryGraphStore] =
    GraphTraversal.checkGraph(graph).map(_ => new InMemoryGraphStore(graph))
}

/**
 * The state of an [[InMemoryGraphStore]] (#2976): nodes by id, and edges by [[Edge.key]] with the order they were
 * last written in and an index of the edges leaving and entering each node, so a write, a delete and a neighbour
 * lookup cost the size of what they touch, not a scan of every edge. Immutable: a write returns a new state, which the
 * store swaps in with one compare-and-set. [[graph]] is the `Graph` view `loadAll` returns, built once per state.
 */
final private[storage] case class StoreState(
  nodes: Map[String, Node],
  edges: HashMap[StoreState.Key, (Long, Edge)],
  order: TreeMap[Long, StoreState.Key],
  out: HashMap[String, Set[StoreState.Key]],
  in: HashMap[String, Set[StoreState.Key]],
  nextSeq: Long
) {
  import StoreState.Key

  /** The graph, edges in the order they were last written in, as the `List`-based store kept them. */
  lazy val graph: Graph = Graph(nodes, order.valuesIterator.map(k => edges(k)._2).toList)

  def withNode(node: Node): StoreState = copy(nodes = nodes.updated(node.id, node))

  /** `edge` replacing the edge with its key, at the end of the order, as `filterNot` then `:+` placed it. */
  def withEdge(edge: Edge): StoreState = {
    val k    = edge.key
    val base = withoutEdge(k)
    base.copy(
      edges = base.edges.updated(k, (base.nextSeq, edge)),
      order = base.order.updated(base.nextSeq, k),
      out = StoreState.add(base.out, edge.source, k),
      in = StoreState.add(base.in, edge.target, k),
      nextSeq = base.nextSeq + 1
    )
  }

  def withoutEdge(k: Key): StoreState =
    edges.get(k) match {
      case None => this
      case Some((seq, _)) =>
        copy(
          edges = edges.removed(k),
          order = order.removed(seq),
          out = StoreState.remove(out, k._1, k),
          in = StoreState.remove(in, k._2, k)
        )
    }

  def withoutNode(id: String): StoreState = {
    val touching = out.getOrElse(id, Set.empty) ++ in.getOrElse(id, Set.empty)
    touching.foldLeft(this)(_.withoutEdge(_)).copy(nodes = nodes - id)
  }

  /** The edges leaving, entering or touching `id`, each once, in the order they were last written in. */
  def edgesOf(id: String, direction: Direction): List[Edge] = {
    val keys = direction match {
      case Direction.Outgoing => out.getOrElse(id, Set.empty)
      case Direction.Incoming => in.getOrElse(id, Set.empty)
      case Direction.Both     => out.getOrElse(id, Set.empty) ++ in.getOrElse(id, Set.empty)
    }
    keys.iterator.map(edges).toList.sortBy(_._1).map(_._2)
  }
}

private[storage] object StoreState {
  type Key = (String, String, String)

  val empty: StoreState = StoreState(Map.empty, HashMap.empty, TreeMap.empty, HashMap.empty, HashMap.empty, 0L)

  /** A state holding `graph`, its repeated edges combined as `Graph.merge` combines them (#2977). */
  def of(graph: Graph): StoreState =
    Graph.distinctEdges(graph.edges).foldLeft(empty.copy(nodes = graph.nodes))(_.withEdge(_))

  private def add(index: HashMap[String, Set[Key]], id: String, k: Key): HashMap[String, Set[Key]] =
    index.updated(id, index.getOrElse(id, Set.empty) + k)

  private def remove(index: HashMap[String, Set[Key]], id: String, k: Key): HashMap[String, Set[Key]] =
    index.get(id) match {
      case Some(keys) =>
        val left = keys - k
        if (left.isEmpty) index.removed(id) else index.updated(id, left)
      case None => index
    }
}
