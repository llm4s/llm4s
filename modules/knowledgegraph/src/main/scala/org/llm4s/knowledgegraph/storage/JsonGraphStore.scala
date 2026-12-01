package org.llm4s.knowledgegraph.storage

import org.llm4s.knowledgegraph.{ Edge, Graph, Node }
import org.llm4s.types.Result
import org.llm4s.error.ProcessingError
import org.llm4s.syntax.toResult

import java.nio.file.{ AtomicMoveNotSupportedException, Files, Path, StandardCopyOption }
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.charset.StandardCharsets
import scala.util.Try

/**
 * JSON-based implementation of GraphStore that persists graphs as JSON files.
 *
 * Thread-safety note: This implementation is NOT thread-safe.
 * For concurrent access, wrap with synchronization or use a thread-safe alternative.
 *
 * The store reads the file once and serves later reads from memory, so it assumes it is the file's only writer:
 * two stores on one path each write their own view. [[load]] re-reads the file and replaces what the store serves.
 * Every write, [[save]] included, is validated and replaces the file whole: the graph is written to a temporary file
 * beside it and moved over it, so a crash or a full disk leaves the previous file, never a truncated one (#2968). A
 * missing file reads as an empty graph; the first write creates it.
 *
 * Edges are kept one per [[org.llm4s.knowledgegraph.Edge.key]] (#2977): a graph given to [[save]], or a file that
 * repeats an edge, has its repeats combined as `Graph.merge` combines them. The file's fields are unchanged.
 *
 * @example
 * {{{
 * val store = new JsonGraphStore(java.nio.file.Paths.get("/tmp/graph.json"))
 * for {
 *   _ <- store.upsertNode(Node("n1", "Person", Map("name" -> ujson.Str("Alice"))))
 *   _ <- store.upsertNode(Node("n2", "Organization"))
 *   _ <- store.upsertEdge(Edge("n1", "n2", "WORKS_FOR"))
 *   graph <- store.loadAll()
 * } yield graph
 * }}}
 *
 * @param path The file path to save/load the graph
 */
class JsonGraphStore(path: Path) extends GraphStore {
  // In-memory cache of the graph - mutable but document this limitation
  private var cachedGraph: Option[Graph] = None

  /** Load from file once */
  private def ensureLoaded(): Result[Graph] =
    cachedGraph match {
      case Some(g) => Right(g)
      case None    => load()
    }

  override def upsertNode(node: Node): Result[Unit] =
    for {
      graph <- ensureLoaded()
      updated = graph.addNode(node)
      _ <- persistGraph(updated)
    } yield {
      cachedGraph = Some(updated)
      ()
    }

  override def upsertEdge(edge: Edge): Result[Unit] =
    for {
      _     <- GraphTraversal.checkRelationshipType(edge.relationship)
      graph <- ensureLoaded()
      // Validate both endpoints exist
      _ <-
        if (graph.hasNode(edge.source) && graph.hasNode(edge.target)) Right(())
        else
          Left(
            ProcessingError(
              "edge_validation",
              s"Edge(${edge.source}->${edge.target}): source or target node does not exist"
            )
          )
      // Enforce upsert semantics: remove any existing edge with the same
      // source, target, and relationship before adding the new edge
      updatedEdges = graph.edges.filterNot { e =>
        e.source == edge.source &&
        e.target == edge.target &&
        e.relationship == edge.relationship
      } :+ edge
      updated = graph.copy(edges = updatedEdges)
      _ <- persistGraph(updated)
    } yield {
      cachedGraph = Some(updated)
      ()
    }

  /**
   * Writes `graph` with one file write (#2976), not one per element: checked first, as [[GraphStore.upsertAll]]
   * describes, and on a `Left`, or a failed write, neither the file nor what the store serves changes. The result, edge
   * order included, is what single upserts of each node and then each edge leave. An empty graph writes nothing.
   */
  override def upsertAll(graph: Graph): Result[Unit] =
    if (graph.nodes.isEmpty && graph.edges.isEmpty) Right(())
    else {
      val edges = Graph.distinctEdges(graph.edges)
      val keys  = edges.iterator.map(_.key).toSet
      for {
        current <- ensureLoaded()
        _       <- GraphTraversal.checkBatch(graph.nodes.keySet, edges)(id => Right(current.hasNode(id)))
        updated = Graph(current.nodes ++ graph.nodes, current.edges.filterNot(e => keys.contains(e.key)) ++ edges)
        _ <- persistGraph(updated)
      } yield cachedGraph = Some(updated)
    }

  override def getNode(id: String): Result[Option[Node]] =
    for {
      graph <- ensureLoaded()
    } yield graph.nodes.get(id)

  override def getNeighbors(nodeId: String, direction: Direction = Direction.Both): Result[Seq[EdgeNodePair]] =
    for {
      graph <- ensureLoaded()
    } yield
      if (!graph.hasNode(nodeId)) {
        Seq.empty
      } else {
        val edges = direction match {
          case Direction.Outgoing => graph.getOutgoingEdges(nodeId)
          case Direction.Incoming => graph.getIncomingEdges(nodeId)
          case Direction.Both     => graph.getConnectedEdges(nodeId)
        }
        edges.flatMap { edge =>
          val neighborId = if (edge.source == nodeId) edge.target else edge.source
          graph.nodes.get(neighborId).map(node => EdgeNodePair(edge, node))
        }
      }

  override def query(filter: GraphFilter): Result[Graph] =
    for {
      _     <- GraphTraversal.checkFilter(filter)
      graph <- ensureLoaded()
    } yield {
      val nodesByLabel =
        filter.nodeLabel.map(label => graph.findNodesByLabel(label).map(n => n.id -> n).toMap).getOrElse(graph.nodes)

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

      val filteredEdges = filter.relationshipType match {
        case Some(rel) =>
          graph.edges.filter(e =>
            e.relationship == rel && nodesByProperty.contains(e.source) && nodesByProperty.contains(e.target)
          )
        case None =>
          graph.edges.filter(e => nodesByProperty.contains(e.source) && nodesByProperty.contains(e.target))
      }

      Graph(nodesByProperty.toMap, filteredEdges)
    }

  override def traverse(startId: String, config: TraversalConfig = TraversalConfig()): Result[Seq[Node]] =
    for {
      graph <- ensureLoaded()
      traversed <- GraphTraversal.bfs(startId, config)(
        nodeId => Right(graph.nodes.get(nodeId)),
        (currentNodeId, direction) => {
          val neighbors = direction match {
            case Direction.Outgoing => graph.getOutgoingEdges(currentNodeId)
            case Direction.Incoming => graph.getIncomingEdges(currentNodeId)
            case Direction.Both     => graph.getConnectedEdges(currentNodeId)
          }

          val nextIds = neighbors.flatMap { edge =>
            val targetId = direction match {
              case Direction.Outgoing => edge.target
              case Direction.Incoming => edge.source
              case Direction.Both =>
                if (edge.source == currentNodeId) edge.target else edge.source
            }
            graph.nodes.get(targetId).map(_.id)
          }

          Right(nextIds)
        }
      )
    } yield traversed

  override def deleteNode(id: String): Result[Unit] =
    for {
      graph <- ensureLoaded()
      updated = graph.copy(
        nodes = graph.nodes - id,
        edges = graph.edges.filter(e => e.source != id && e.target != id)
      )
      _ <- persistGraph(updated)
    } yield {
      cachedGraph = Some(updated)
      ()
    }

  override def deleteEdge(source: String, target: String, relationship: String): Result[Unit] =
    for {
      graph <- ensureLoaded()
      updated = graph.copy(
        edges = graph.edges.filter(e => !(e.source == source && e.target == target && e.relationship == relationship))
      )
      _ <- persistGraph(updated)
    } yield {
      cachedGraph = Some(updated)
      ()
    }

  override def loadAll(): Result[Graph] =
    ensureLoaded()

  override def stats(): Result[GraphStats] =
    ensureLoaded().map(GraphTraversal.stats)

  /** Persist graph to file: written beside it, then moved over it, so the file is always whole */
  private def persistGraph(graph: Graph): Result[Unit] = Try {
    val nodesJson = graph.nodes.values.map { node =>
      ujson.Obj(
        "id"         -> node.id,
        "label"      -> node.label,
        "properties" -> ujson.Obj.from(node.properties)
      )
    }

    val edgesJson = graph.edges.map { edge =>
      ujson.Obj(
        "source"       -> edge.source,
        "target"       -> edge.target,
        "relationship" -> edge.relationship,
        "properties"   -> ujson.Obj.from(edge.properties)
      )
    }

    val json = ujson.Obj(
      "nodes" -> ujson.Arr.from(nodesJson),
      "edges" -> ujson.Arr.from(edgesJson)
    )

    writeAtomically(json.render(indent = 2).getBytes(StandardCharsets.UTF_8))
  }.toResult

  private def writeAtomically(bytes: Array[Byte]): Unit = {
    val target = path.toAbsolutePath
    // createFile, not createTempFile: a new graph file gets the umask's permissions, as Files.write gave it, rather
    // than createTempFile's owner-only ones
    val tmp = Files.createFile(target.resolveSibling(s".${target.getFileName}.${java.util.UUID.randomUUID()}.tmp"))
    val moved = Try {
      keepPermissions(target, tmp)
      Files.write(tmp, bytes)
      Try(Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)).recover {
        case _: AtomicMoveNotSupportedException => Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
      }.get
    }
    if (moved.isFailure) Files.deleteIfExists(tmp)
    moved.map(_ => ()).get
  }

  /** Gives `tmp` the POSIX permissions of an existing `target`, so replacing the file does not change who can read it. */
  private def keepPermissions(target: Path, tmp: Path): Unit =
    if (Files.exists(target)) {
      Option(Files.getFileAttributeView(target, classOf[PosixFileAttributeView])).foreach { view =>
        Files.setPosixFilePermissions(tmp, view.readAttributes().permissions())
      }
    }

  /** Writes `graph` if it is valid, its repeated edges collapsed (#2977), and makes it what the store serves. */
  private def replaceWith(graph: Graph): Result[Unit] = {
    val distinct = graph.copy(edges = Graph.distinctEdges(graph.edges))
    for {
      _ <- GraphTraversal.checkGraph(distinct)
      _ <- persistGraph(distinct)
    } yield cachedGraph = Some(distinct)
  }

  /**
   * Reads the file, validates it, and makes it what the store serves. A missing file is an empty graph, and is not
   * created.
   */
  def load(): Result[Graph] =
    readFile().map { g =>
      cachedGraph = Some(g)
      g
    }

  private def readFile(): Result[Graph] =
    if (!Files.exists(path)) {
      Right(Graph.empty)
    } else {
      Try {
        val content = new String(Files.readAllBytes(path), StandardCharsets.UTF_8)
        val json    = ujson.read(content)

        val nodes = json("nodes").arr
          .map { n =>
            val id    = n("id").str
            val label = n("label").str
            val props = if (n.obj.contains("properties")) {
              n("properties").obj.toMap
            } else {
              Map.empty[String, ujson.Value]
            }
            Node(id, label, props)
          }
          .map(n => n.id -> n)
          .toMap

        val edges = json("edges").arr.map { e =>
          val source = e("source").str
          val target = e("target").str
          val rel    = e("relationship").str
          val props = if (e.obj.contains("properties")) {
            e("properties").obj.toMap
          } else {
            Map.empty[String, ujson.Value]
          }
          Edge(source, target, rel, props)
        }.toList

        // A file written before #2977 may repeat an edge: it loads as one edge per key, merged in file order
        val graph = Graph(nodes, Graph.distinctEdges(edges))

        // Validate graph integrity at load boundary
        graph.validate().map(_ => graph)
      }.toResult.flatten
    }

  /**
   * Replaces the stored graph with `graph`, which later reads and writes then build on. A graph that [[load]] would
   * refuse, such as one with an edge to a missing node, is a `Left`, and nothing is written; so is one with an edge
   * whose relationship type is empty or whitespace-only, which [[upsertEdge]] refuses (#3334). Repeated edges with one
   * key are written as one, combined as `Graph.merge` combines them (#2977).
   */
  def save(graph: Graph): Result[Unit] = replaceWith(graph)
}
