package org.llm4s.knowledgegraph.storage

import org.llm4s.error.ValidationError
import org.llm4s.knowledgegraph.{ DocumentProvenance, Edge, Graph, Node }
import org.llm4s.types.Result

/**
 * What [[GraphStore.removeDocument]] did (#2979). An element the document was the last source of is deleted; one other
 * documents still cite is kept, with the document taken out of its provenance. Each list is sorted.
 *
 * @param documentId The id of the document removed
 * @param deletedNodeIds The nodes deleted, because the document was their only source
 * @param keptNodeIds The nodes kept because other documents still cite them; their properties are as they were
 * @param deletedEdges The keys of the edges deleted: the document was their only source, or an end was deleted
 * @param keptEdges The keys of the edges kept because other documents still cite them
 */
final case class DocumentRemoval(
  documentId: String,
  deletedNodeIds: Seq[String],
  keptNodeIds: Seq[String],
  deletedEdges: Seq[(String, String, String)],
  keptEdges: Seq[(String, String, String)]
) {

  /** Whether the store held nothing from the document. */
  def isEmpty: Boolean = deletedNodeIds.isEmpty && keptNodeIds.isEmpty && deletedEdges.isEmpty && keptEdges.isEmpty
}

/** The one rule every store's [[GraphStore.removeDocument]] follows, worked out from the elements it reads. */
private[knowledgegraph] object DocumentRemovals {

  /** The elements the document touches: what to delete, and what to keep with the document taken out. */
  final case class Plan(
    deleteNodes: Vector[String],
    keepNodes: Vector[Node],
    deleteEdges: Vector[Edge],
    keepEdges: Vector[Edge]
  ) {
    def ++(other: Plan): Plan =
      Plan(
        deleteNodes ++ other.deleteNodes,
        keepNodes ++ other.keepNodes,
        deleteEdges ++ other.deleteEdges,
        keepEdges ++ other.keepEdges
      )

    def isEmpty: Boolean = deleteNodes.isEmpty && keepNodes.isEmpty && deleteEdges.isEmpty && keepEdges.isEmpty

    /** A kept edge with a deleted end goes with that end, as `deleteNode` takes it. */
    def resolved: Plan = {
      val gone              = deleteNodes.toSet
      val (cascade, intact) = keepEdges.partition(e => gone.contains(e.source) || gone.contains(e.target))
      copy(deleteEdges = deleteEdges ++ cascade, keepEdges = intact)
    }

    def report(documentId: String): DocumentRemoval =
      DocumentRemoval(
        documentId,
        deleteNodes.distinct.sorted,
        keepNodes.map(_.id).distinct.sorted,
        deleteEdges.map(_.key).distinct.sorted,
        keepEdges.map(_.key).distinct.sorted
      )
  }

  val empty: Plan = Plan(Vector.empty, Vector.empty, Vector.empty, Vector.empty)

  /** The plan for the elements given: each one citing `documentId` is deleted when it is its last source. */
  def plan(nodes: Iterable[Node], edges: Iterable[Edge], documentId: String): Plan = {
    val (deleteNodes, keepNodes) = nodes.iterator
      .map(n => n -> DocumentProvenance.sources(n))
      .filter(_._2.contains(documentId))
      .toVector
      .partition(_._2 == Set(documentId))
    val (deleteEdges, keepEdges) = edges.iterator
      .map(e => e -> DocumentProvenance.sources(e))
      .filter(_._2.contains(documentId))
      .toVector
      .partition(_._2 == Set(documentId))
    Plan(
      deleteNodes.map(_._1.id),
      keepNodes.map { case (n, s) => DocumentProvenance.withSources(n, s - documentId) },
      deleteEdges.map(_._1),
      keepEdges.map { case (e, s) => DocumentProvenance.withSources(e, s - documentId) }
    )
  }

  /** `graph` with a resolved plan applied: deleted nodes go with every edge they end, as `deleteNode` does. */
  def applyTo(graph: Graph, plan: Plan): Graph = {
    val goneNodes = plan.deleteNodes.toSet
    val goneEdges = plan.deleteEdges.map(_.key).toSet
    val kept      = plan.keepEdges.map(e => e.key -> e).toMap
    val nodes     = (graph.nodes -- goneNodes) ++ plan.keepNodes.map(n => n.id -> n)
    val edges = graph.edges.collect {
      case e if !goneEdges.contains(e.key) && !goneNodes.contains(e.source) && !goneNodes.contains(e.target) =>
        kept.getOrElse(e.key, e)
    }
    Graph(nodes, edges)
  }

  /** A blank document id names no document. */
  def checkId(documentId: String): Result[Unit] =
    if (documentId.trim.isEmpty) Left(ValidationError("documentId", Seq("the document id is blank"))) else Right(())

  /** The nodes read per page while a store without its own removal looks for a document's elements. */
  val ScanPageSize: Int = 1000
}
