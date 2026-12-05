package org.llm4s.knowledgegraph

/**
 * How a node or edge records the documents it came from, in a form every [[storage.GraphStore]] persists (#2979).
 *
 * Provenance is the reserved property [[SourcesKey]]: a JSON array of the ids of the
 * [[extraction.DocumentSource]]s that contributed the element, sorted. It travels with the element through
 * `upsertNode`, `upsertEdge`, `upsertAll`, `loadAll` and the paged reads, so the in-memory, JSON and Neo4j stores keep
 * it with no store-specific table. [[extraction.SourceTrackedGraph.stamped]] writes it,
 * [[extraction.SourceTrackedGraph.fromStamped]] reads it back, [[storage.GraphStore.removeDocument]] removes a document
 * by it, and Graph QA cites it.
 *
 * An element without the property has no recorded provenance: removing a document never touches it. Do not use
 * [[SourcesKey]] for anything else: a value under it is read as document ids.
 */
object DocumentProvenance {

  /** The reserved property holding an element's source document ids. */
  val SourcesKey: String = "_llm4s_sources"

  /** The document ids recorded in these properties; none when [[SourcesKey]] is absent or not an array of strings. */
  def sources(properties: Map[String, ujson.Value]): Set[String] =
    properties.get(SourcesKey) match {
      case Some(ujson.Arr(values)) => values.iterator.collect { case ujson.Str(s) => s }.toSet
      case _                       => Set.empty
    }

  /** The ids of the documents that contributed `node`. */
  def sources(node: Node): Set[String] = sources(node.properties)

  /** The ids of the documents that contributed `edge`. */
  def sources(edge: Edge): Set[String] = sources(edge.properties)

  /** Whether these properties record any provenance. */
  def isTracked(properties: Map[String, ujson.Value]): Boolean = properties.contains(SourcesKey)

  /** `node` recording exactly `documentIds`; with none, the property is removed. */
  def withSources(node: Node, documentIds: Set[String]): Node =
    node.copy(properties = stamp(node.properties, documentIds))

  /** `edge` recording exactly `documentIds`; with none, the property is removed. */
  def withSources(edge: Edge, documentIds: Set[String]): Edge =
    edge.copy(properties = stamp(edge.properties, documentIds))

  /** The properties without the provenance property: the element's facts, as a prompt should show them. */
  def facts(properties: Map[String, ujson.Value]): Map[String, ujson.Value] = properties - SourcesKey

  private def stamp(properties: Map[String, ujson.Value], documentIds: Set[String]): Map[String, ujson.Value] =
    if (documentIds.isEmpty) properties - SourcesKey
    else properties.updated(SourcesKey, ujson.Arr.from(documentIds.toSeq.sorted.map(ujson.Str(_))))
}
