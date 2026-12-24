package org.llm4s.knowledgegraph.storage

import org.llm4s.knowledgegraph.{ Edge, Graph, Node }
import org.llm4s.types.Result
import org.llm4s.error.ProcessingError
import java.util.concurrent.atomic.AtomicReference
import scala.annotation.tailrec
import scala.collection.immutable.{ TreeMap, TreeSet }

/**
 * In-memory implementation of GraphStore using atomic references for thread-safe updates.
 *
 * Thread-safety: This implementation is thread-safe via CAS (Compare-And-Swap) atomic operations.
 * All mutations use linearizable atomic updates to ensure consistency under concurrent access.
 *
 * Performance: nodes are kept in id order and edges indexed by both ends, so a write, a neighbour read or a page costs
 * the logarithm of the graph's size and the degree of the nodes involved, not a scan of every edge (#2976).
 * [[loadAll]], [[query]] and [[stats]] build a view of the whole graph, once per change. Not suitable for graphs
 * requiring persistence.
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
  import InMemoryGraphStore.State

  // Thread-safe state management via atomic reference
  private val stateRef = new AtomicReference[State](State.of(initialGraph))

  override def upsertNode(node: Node): Result[Unit] =
    atomicUpdate(state => Right(state.withNode(node)))

  override def upsertEdge(edge: Edge): Result[Unit] =
    GraphTraversal
      .checkRelationshipType(edge.relationship)
      .flatMap(_ =>
        atomicUpdate { state =>
          // CAS correctness: re-check node existence on every retry
          if (!state.nodes.contains(edge.source) || !state.nodes.contains(edge.target))
            Left(ProcessingError("validation", "source or target node does not exist"))
          else Right(state.withEdge(edge))
        }
      )

  /** All or nothing, in one atomic update: a `Left` leaves the store as it was (#2976). */
  override def upsertAll(graph: Graph): Result[Unit] = {
    val edges = Graph.distinctEdges(graph.edges)
    edges
      .foldLeft[Result[Unit]](Right(()))((acc, e) =>
        acc.flatMap(_ => GraphTraversal.checkRelationshipType(e.relationship))
      )
      .flatMap { _ =>
        atomicUpdate { state =>
          val withNodes = graph.nodes.valuesIterator.foldLeft(state)(_.withNode(_))
          val missing = edges.iterator
            .flatMap(e => Iterator(e.source, e.target))
            .filterNot(withNodes.nodes.contains)
            .toVector
            .distinct
            .sorted
          GraphTraversal.checkEndpoints(missing).map(_ => edges.foldLeft(withNodes)(_.withEdge(_)))
        }
      }
  }

  override def getNode(id: String): Result[Option[Node]] =
    Right(stateRef.get().nodes.get(id))

  override def getNeighbors(nodeId: String, direction: Direction = Direction.Both): Result[Seq[EdgeNodePair]] = {
    val state = stateRef.get()
    if (!state.nodes.contains(nodeId)) Right(Seq.empty)
    else
      Right(state.incident(nodeId, direction).flatMap { edge =>
        val neighborId = if (edge.source == nodeId) edge.target else edge.source
        state.nodes.get(neighborId).map(node => EdgeNodePair(edge, node))
      })
  }

  override def query(filter: GraphFilter): Result[Graph] =
    GraphTraversal.checkFilter(filter).map(_ => GraphTraversal.filtered(stateRef.get().graph, filter))

  /**
   * Reads only the page: the nodes are kept in id order, so a page costs its own nodes and their edges, plus the
   * non-matching nodes skipped on the way, rather than the whole graph (#2976).
   */
  override def queryPage(filter: GraphFilter, limit: Int, after: Option[String] = None): Result[GraphPage] =
    for {
      _ <- GraphTraversal.checkPageLimit(limit)
      _ <- GraphTraversal.checkFilter(filter)
    } yield {
      val state = stateRef.get()
      val from  = after.fold(state.nodes.valuesIterator)(a => state.nodes.valuesIteratorFrom(a).dropWhile(_.id == a))
      // No `take(limit + 1)` lookahead: it overflows at Int.MaxValue
      val matching = from.filter(GraphTraversal.matches(_, filter))
      val keptB    = Vector.newBuilder[Node]
      var count    = 0
      while (count < limit && matching.hasNext) {
        keptB += matching.next()
        count += 1
      }
      val kept = keptB.result()
      val more = matching.hasNext
      val edges = kept.flatMap { n =>
        state.incident(n.id, Direction.Outgoing).filter { e =>
          filter.relationshipType.forall(_ == e.relationship) &&
          state.nodes.get(e.target).exists(GraphTraversal.matches(_, filter))
        }
      }
      GraphPage(
        Graph(kept.iterator.map(n => n.id -> n).toMap, edges.toList),
        if (more) kept.lastOption.map(_.id) else None
      )
    }

  /** One pass over the nodes of one snapshot (#2985). */
  override def findByName(lookup: NameLookup): Result[Seq[Seq[Node]]] =
    NameSearch.start(lookup).map(_.in(stateRef.get().nodes.valuesIterator).result)

  override def traverse(startId: String, config: TraversalConfig = TraversalConfig()): Result[Seq[Node]] = {
    val state = stateRef.get()
    GraphTraversal.bfs(startId, config)(
      nodeId => Right(state.nodes.get(nodeId)),
      (currentNodeId, direction) =>
        Right(
          GraphTraversal
            .otherEnds(currentNodeId, direction, state.incident(currentNodeId, direction))
            .filter(state.nodes.contains)
        )
    )
  }

  override def deleteNode(id: String): Result[Unit] =
    atomicUpdate(state => Right(state.withoutNode(id)))

  override def deleteEdge(source: String, target: String, relationship: String): Result[Unit] =
    atomicUpdate(state => Right(state.withoutEdge((source, target, relationship))))

  /** In one atomic update: concurrent readers see the document whole or gone (#2979). */
  override def removeDocument(documentId: String): Result[DocumentRemoval] = {
    @tailrec
    def loop(): DocumentRemoval = {
      val current = stateRef.get()
      val graph   = current.graph
      val plan    = DocumentRemovals.plan(graph.nodes.values, graph.edges, documentId).resolved
      val next = plan.deleteNodes.foldLeft(
        plan.keepEdges.foldLeft(
          plan.keepNodes.foldLeft(plan.deleteEdges.foldLeft(current)((s, e) => s.withoutEdge(e.key)))(_.withNode(_))
        )(_.withEdge(_))
      )(_.withoutNode(_))
      if (plan.isEmpty || stateRef.compareAndSet(current, next)) plan.report(documentId) else loop()
    }
    DocumentRemovals.checkId(documentId).map(_ => loop())
  }

  override def loadAll(): Result[Graph] =
    Right(stateRef.get().graph)

  override def stats(): Result[GraphStats] =
    Right(GraphTraversal.stats(stateRef.get().graph))

  /**
   * Atomically updates the store's state using Compare-And-Swap.
   * Ensures linearizable consistency for concurrent access.
   *
   * @param fn Function to apply to current state
   * @return Right(()) once the new state is in place, or `fn`'s error
   */
  @tailrec
  private def atomicUpdate(fn: State => Result[State]): Result[Unit] = {
    val current = stateRef.get()
    fn(current) match {
      case Left(err) => Left(err)
      case Right(next) =>
        if (stateRef.compareAndSet(current, next)) Right(())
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

  private type EdgeKey = (String, String, String)

  /**
   * The store's state (#2976): nodes in id order, edges by write sequence (a re-upserted edge moves to the end, as it
   * did in the edge list), and each node's outgoing and incoming edge sequences. Every write and every neighbour read
   * costs the logarithm of the graph's size times the nodes' degree, never a scan of every edge. The [[graph]] view is
   * built on first use, once per state.
   */
  final private case class State(
    nodes: TreeMap[String, Node],
    edges: TreeMap[Long, Edge],
    seqOf: Map[EdgeKey, Long],
    out: Map[String, TreeSet[Long]],
    in: Map[String, TreeSet[Long]],
    nextSeq: Long
  ) {
    lazy val graph: Graph = Graph(nodes, edges.valuesIterator.toList)

    def withNode(node: Node): State = copy(nodes = nodes.updated(node.id, node))

    def withEdge(edge: Edge): State = {
      val s   = withoutEdge(edge.key)
      val seq = s.nextSeq
      s.copy(
        edges = s.edges.updated(seq, edge),
        seqOf = s.seqOf.updated(edge.key, seq),
        out = State.add(s.out, edge.source, seq),
        in = State.add(s.in, edge.target, seq),
        nextSeq = seq + 1
      )
    }

    def withoutEdge(key: EdgeKey): State = seqOf.get(key) match {
      case None => this
      case Some(seq) =>
        copy(
          edges = edges - seq,
          seqOf = seqOf - key,
          out = State.remove(out, key._1, seq),
          in = State.remove(in, key._2, seq)
        )
    }

    /** Without the node and every edge to or from it. */
    def withoutNode(id: String): State = {
      val incidentKeys = (out.getOrElse(id, TreeSet.empty[Long]) ++ in.getOrElse(id, TreeSet.empty[Long])).toSeq
        .flatMap(edges.get)
        .map(_.key)
      val s = incidentKeys.foldLeft(this)(_.withoutEdge(_))
      s.copy(nodes = s.nodes - id, out = s.out - id, in = s.in - id)
    }

    /** The edges incident to `id` in `direction`, in write order; a self-loop once. */
    def incident(id: String, direction: Direction): Seq[Edge] = {
      def of(m: Map[String, TreeSet[Long]]) = m.getOrElse(id, TreeSet.empty[Long])
      val seqs = direction match {
        case Direction.Outgoing => of(out)
        case Direction.Incoming => of(in)
        case Direction.Both     => of(out) ++ of(in)
      }
      seqs.toSeq.flatMap(edges.get)
    }
  }

  private object State {
    def of(graph: Graph): State =
      Graph
        .distinctEdges(graph.edges)
        .foldLeft(State(TreeMap.from(graph.nodes), TreeMap.empty, Map.empty, Map.empty, Map.empty, 0L))(_.withEdge(_))

    private def add(m: Map[String, TreeSet[Long]], id: String, seq: Long): Map[String, TreeSet[Long]] =
      m.updated(id, m.getOrElse(id, TreeSet.empty[Long]) + seq)

    private def remove(m: Map[String, TreeSet[Long]], id: String, seq: Long): Map[String, TreeSet[Long]] =
      m.get(id) match {
        case None => m
        case Some(seqs) =>
          val left = seqs - seq
          if (left.isEmpty) m - id else m.updated(id, left)
      }
  }

  /**
   * A store holding `graph`, checked as `JsonGraphStore.save` checks a graph (#2977): an edge to a missing node, or
   * one whose relationship type is empty or whitespace-only, is a `Left`. Repeated edges with one [[Edge.key]] are
   * collapsed as `Graph.merge` collapses them.
   */
  def fromGraph(graph: Graph): Result[InMemoryGraphStore] =
    GraphTraversal.checkGraph(graph).map(_ => new InMemoryGraphStore(graph))
}
