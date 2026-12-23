package org.llm4s.knowledgegraph.extraction

import org.llm4s.error.LLMError
import org.llm4s.knowledgegraph.{ DocumentProvenance, Edge, Graph, Node }
import org.llm4s.knowledgegraph.storage.{ Direction, DocumentRemoval, GraphStore }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.types.Result
import org.slf4j.LoggerFactory

/**
 * Configuration for multi-document graph extraction.
 *
 * @example
 * {{{
 * val config = ExtractionConfig(
 *   schema = Some(ExtractionSchema.simple(Seq("Person", "Org"), Seq("WORKS_FOR"))),
 *   enableCoreference = true,
 *   enableEntityLinking = true
 * )
 * }}}
 *
 * @param schema Optional schema to constrain extraction. When absent, free-form extraction is used.
 * @param enableCoreference Whether to run coreference resolution on each document before extraction
 * @param enableEntityLinking Whether to run entity linking (deduplication) after merging documents
 * @param llmDisambiguation Whether to use LLM-assisted disambiguation during entity linking
 * @param maxChunkChars The longest text sent in one extraction (and coreference) call; a longer document is split at
 *                      paragraph, then sentence, boundaries and each piece extracted on its own (#2978)
 * @param maxDisambiguationCandidates The most candidate pairs disambiguation asks the model about
 * @param disambiguationBatchSize The most candidate pairs in one disambiguation call
 */
case class ExtractionConfig(
  schema: Option[ExtractionSchema] = None,
  enableCoreference: Boolean = true,
  enableEntityLinking: Boolean = true,
  llmDisambiguation: Boolean = false,
  maxChunkChars: Int = ExtractionConfig.DefaultMaxChunkChars,
  maxDisambiguationCandidates: Int = EntityLinker.DefaultMaxCandidates,
  disambiguationBatchSize: Int = EntityLinker.DefaultBatchSize
)

object ExtractionConfig {

  /** The default of `maxChunkChars`: about 2,000 tokens of English. */
  val DefaultMaxChunkChars: Int = 8000
}

/**
 * A document that could not be extracted, and why (#2978).
 *
 * @param source The document
 * @param error  The error as it happened: the provider's own error for a failed model call, a `ProcessingError` for a
 *               reply that stayed malformed after one retry or was cut at the output limit
 */
final case class DocumentFailure(source: DocumentSource, error: LLMError)

/**
 * A multi-document extraction: the graph of every document that could be extracted, and what happened to each
 * (#2971, #2978).
 *
 * @param graph       The merged, linked graph of the documents that were extracted
 * @param validations Each newly extracted document's [[ValidationResult]], keyed by its source id; empty when no schema
 *                    is configured. Its node ids are the document's own, before they are namespaced (prefixed `cN.` by
 *                    chunk when the document was split).
 * @param failures    The documents that could not be extracted, in input order; their text added nothing to `graph`
 * @param dropped     What the tolerant parser dropped or repaired in each document's replies, keyed by source id;
 *                    documents with nothing dropped are absent
 * @param linking     What entity linking did, and what disambiguation could not do
 */
final case class GraphExtraction(
  graph: SourceTrackedGraph,
  validations: Map[String, ValidationResult],
  failures: Seq[DocumentFailure] = Seq.empty,
  dropped: Map[String, Seq[String]] = Map.empty,
  linking: LinkingReport = LinkingReport.empty
) {

  /** Every violation, with the id of the document it came from. */
  def violations: Seq[(String, SchemaViolation)] =
    validations.toSeq.sortBy(_._1).flatMap { case (doc, v) => v.violations.map(doc -> _) }

  /** Whether every document was extracted. */
  def allExtracted: Boolean = failures.isEmpty
}

/**
 * Orchestrates multi-document knowledge graph extraction.
 *
 * Composes the extraction pipeline:
 *   1. Per document: coreference resolution → schema-guided (or free-form) extraction → schema validation
 *   2. After all documents: merge graphs → entity linking → final SourceTrackedGraph
 *
 * Supports incremental building: pass an existing `SourceTrackedGraph` to add new documents
 * without re-extracting from previously processed ones.
 *
 * @example
 * {{{
 * val builder = new MultiDocumentGraphBuilder(llmClient, ExtractionConfig(
 *   schema = Some(ExtractionSchema.simple(Seq("Person", "Org"), Seq("WORKS_FOR")))
 * ))
 * val docs = Seq(
 *   ("Alice works at Acme.", DocumentSource("doc1", "Report 1")),
 *   ("Bob works at Acme.", DocumentSource("doc2", "Report 2"))
 * )
 * val result = builder.extractDocuments(docs) // Result[GraphExtraction]
 * }}}
 *
 * With a `store`, the builder persists what it builds (#2979): after linking, [[extractDocuments]] and
 * [[replaceDocument]] write every node and edge the call's documents contributed, each recording its source document
 * ids in [[org.llm4s.knowledgegraph.DocumentProvenance.SourcesKey]], so `GraphStore.removeDocument` can later take a
 * document out and Graph QA can cite it. Linking sees only `existingGraph`: to link new documents against everything
 * the store holds, pass `SourceTrackedGraph.fromStamped` of it. To extract a document the store already holds again,
 * use [[replaceDocument]]; [[extractDocuments]] would leave the old version's elements beside the new.
 *
 * @param llmClient The LLM client used by all pipeline components
 * @param config Configuration controlling which pipeline stages are enabled
 * @param store The store to write each extraction to, after linking; `None` (the default) keeps results in memory
 */
class MultiDocumentGraphBuilder(
  llmClient: LLMClient,
  config: ExtractionConfig = ExtractionConfig(),
  store: Option[GraphStore] = None
) {
  private val logger = LoggerFactory.getLogger(getClass)

  private val coreferenceResolver = new CoreferenceResolver(llmClient)
  private val schemaExtractor     = new SchemaGuidedExtractor(llmClient)
  private val freeFormExtractor   = new FreeFormExtractor(llmClient)
  private val entityLinkerInstance = new EntityLinker(
    if (config.llmDisambiguation) Some(llmClient) else None,
    config.maxDisambiguationCandidates,
    config.disambiguationBatchSize
  )

  /**
   * Extracts a knowledge graph from a single document with source provenance.
   *
   * Runs the full per-document pipeline: coreference → extraction → validation, on each piece of a document longer
   * than `maxChunkChars`.
   *
   * @param text The document text to extract from
   * @param source The document source metadata; a blank id is a `Left`
   * @return A SourceTrackedGraph containing entities from this document, under the model's ids (prefixed `cN.` by piece
   *         when the document was split), or the first piece's error
   */
  def extractDocument(text: String, source: DocumentSource): Result[SourceTrackedGraph] =
    DocumentSource
      .validateIds(Seq(source))
      .flatMap(_ => extractValidated(text))
      .map(doc => SourceTrackedGraph.fromGraph(doc.chunks.reduceOption(_.merge(_)).getOrElse(Graph.empty), source))

  /**
   * One document's extraction: each piece's valid graph (ids prefixed `cN.` when there are several pieces), the
   * merged validation result when a schema is configured, and what the parser dropped.
   */
  final private case class DocumentGraph(
    chunks: Vector[Graph],
    validation: Option[ValidationResult],
    dropped: Seq[String]
  )

  private def extractValidated(text: String): Result[DocumentGraph] = {
    val pieces = TextChunks.split(text, math.max(1, config.maxChunkChars))
    val perPiece = pieces.zipWithIndex.foldLeft[Result[Vector[(Graph, Option[ValidationResult], Seq[String])]]](
      Right(Vector.empty)
    ) { case (acc, (piece, k)) =>
      for {
        done         <- acc
        resolvedText <- resolveCoref(piece)
        parsed       <- extractGraph(resolvedText)
      } yield {
        val graph =
          if (pieces.size == 1) parsed.graph else SourceTrackedGraph.prefixed(parsed.graph, s"c${k + 1}.")
        val (valid, validation) = validateGraph(graph)
        val prefix              = if (pieces.size == 1) "" else s"chunk ${k + 1}: "
        done :+ ((valid, validation, parsed.dropped.map(prefix + _)))
      }
    }
    perPiece.map { results =>
      val validations = results.flatMap(_._2)
      val merged = validations.reduceOption { (a, b) =>
        ValidationResult(
          a.validGraph.merge(b.validGraph),
          a.outOfSchemaNodes ++ b.outOfSchemaNodes,
          a.outOfSchemaEdges ++ b.outOfSchemaEdges,
          a.violations ++ b.violations
        )
      }
      DocumentGraph(results.map(_._1), merged, results.flatMap(_._3))
    }
  }

  /**
   * Extracts knowledge graphs from multiple documents and merges them into a single graph.
   *
   * Runs the full pipeline per document, merges the results, then applies entity linking. Supports incremental
   * building via the `existingGraph` parameter.
   *
   * A document that fails is reported in [[GraphExtraction.failures]] with its source and the error as it happened,
   * and the others are still extracted (#2978): a provider error, or a reply that stayed malformed after one retry,
   * costs that document only. Disambiguation degrades the same way ([[GraphExtraction.linking]]).
   *
   * Each source id namespaces its document's node ids, so before any extraction the call returns a `Left` when an id
   * is blank, two documents share one, or a document's id is already a source of `existingGraph`; re-extracting a
   * document into a graph that already holds it would mix its old and new entities.
   *
   * @param documents Sequence of (text, source) pairs to extract from
   * @param existingGraph Optional existing graph to build upon incrementally
   * With a store, the documents extracted are then written to it, with their provenance; a store error is a `Left`.
   * A document whose id the store has seen before, and removed, is namespaced `<id>#2__`, `#3__`, ... when the store
   * still holds another document's node at an id the document would take, as [[replaceDocument]] namespaces one.
   *
   * @return The graph of the documents extracted, each document's validation, failures and dropped elements, and the
   *         linking report; a `Left` only for the source ids or a store error
   */
  def extractDocuments(
    documents: Seq[(String, DocumentSource)],
    existingGraph: Option[SourceTrackedGraph] = None
  ): Result[GraphExtraction] = {
    val base = existingGraph.getOrElse(SourceTrackedGraph.empty)
    for {
      _          <- DocumentSource.validateIds(base.sources ++ documents.map(_._2))
      extraction <- build(documents.map { case (text, source) => (source, extractValidated(text)) }, base, Set.empty)
      _          <- persist(extraction, documents.map(_._2.id).toSet)
    } yield extraction
  }

  /**
   * Replaces a document with a new version of it (#2979): extracts `text`, then takes the old version out of
   * `existingGraph` and of the store, if the builder has one, and adds the new one. The old version goes as
   * [[SourceTrackedGraph.removeDocument]] and `GraphStore.removeDocument` take a document out: an element only it
   * contributed is deleted, and an element other documents also contributed keeps them. A document neither holds is
   * simply added.
   *
   * The text is extracted first, so a failed extraction is a `Left` and leaves the old version where it was. The new
   * version's node ids are namespaced afresh (`<id>#2__`, `#3__`, ...) when nodes of the old version survive under
   * the source id, or when the store holds another document's node at an id the new version would take, so a new
   * entity never takes the id of an old one another document still cites. Entity linking runs against
   * `existingGraph`; with only a store, the new version is linked within itself.
   *
   * With a store, the old version is removed and the new one written in two steps; a store failure in between leaves
   * the document out of the store until the call is repeated.
   *
   * @param text The new version's text
   * @param source The document; its id names the version to replace, and a blank id is a `Left`
   * @param existingGraph The graph holding the old version, if it is held in memory
   * @return The graph with the new version in place of the old, its validation, what the parser dropped and the
   *         linking report; a `Left` for the source id, a failed extraction or a store error
   */
  def replaceDocument(
    text: String,
    source: DocumentSource,
    existingGraph: Option[SourceTrackedGraph] = None
  ): Result[GraphExtraction] = {
    val base = existingGraph.getOrElse(SourceTrackedGraph.empty).removeDocument(source.id)
    for {
      _          <- DocumentSource.validateIds(base.sources :+ source)
      doc        <- extractValidated(text)
      removed    <- store.fold[Result[Option[DocumentRemoval]]](Right(None))(_.removeDocument(source.id).map(Some(_)))
      extraction <- build(Seq(source -> Right(doc)), base, removed.fold(Set.empty[String])(_.keptNodeIds.toSet))
      _          <- persist(extraction, Set(source.id))
    } yield extraction
  }

  /**
   * Adds each extracted document to `base` and links the result. A document is namespaced by its source id, or by
   * the first `<id>#n` that is free: no node of `base` or of `taken` lies under it, and the store holds no other
   * document's node at an id the document would take ([[namespaceIn]]). A store error there is a `Left`.
   */
  private def build(
    documents: Seq[(DocumentSource, Result[DocumentGraph])],
    base: SourceTrackedGraph,
    taken: Set[String]
  ): Result[GraphExtraction] =
    documents
      .foldLeft[Result[GraphExtraction]](Right(GraphExtraction(base, Map.empty))) { case (soFar, (source, result)) =>
        soFar.flatMap { acc =>
          result match {
            case Left(error) =>
              logger.warn(s"Document ${source.id} was not extracted: ${error.message}")
              Right(acc.copy(failures = acc.failures :+ DocumentFailure(source, error)))
            case Right(doc) =>
              namespaceIn(source, doc, acc.graph.graph.nodes.keySet ++ taken).map { namespace =>
                acc.copy(
                  graph = doc.chunks.foldLeft(acc.graph)((g, chunk) => g.addDocument(chunk, source, namespace)),
                  validations = acc.validations ++ doc.validation.map(source.id -> _),
                  dropped = if (doc.dropped.isEmpty) acc.dropped else acc.dropped + (source.id -> doc.dropped)
                )
              }
          }
        }
      }
      .flatMap { extracted =>
        linked(extracted.graph, base).map { case (graph, report) => extracted.copy(graph = graph, linking = report) }
      }

  /**
   * The namespace for `doc`'s node ids: the first of `<id>`, `<id>#2`, `<id>#3`, ... under which no node of `taken`
   * lies and, with a store, under which no id the document would take is held by the store for another document.
   *
   * `taken` alone is not enough (#2979): a node an earlier removal kept for another document is in neither the graph
   * in memory nor this call's `DocumentRemoval.keptNodeIds`, so only the store knows that its id is in use. The store
   * is asked for the document's own ids, one `getNode` each, never for the whole graph. A stored node whose only
   * source is this document is the document's own, and does not make the namespace taken.
   */
  private def namespaceIn(source: DocumentSource, doc: DocumentGraph, taken: Set[String]): Result[String] = {
    def heldForAnother(id: String): Result[Boolean] =
      store.fold[Result[Boolean]](Right(false)) {
        _.getNode(id).map(_.exists(node => DocumentProvenance.sources(node) != Set(source.id)))
      }

    @scala.annotation.tailrec
    def inUse(ids: List[String]): Result[Boolean] = ids match {
      case Nil => Right(false)
      case id :: rest =>
        heldForAnother(id) match {
          case Right(false) => inUse(rest)
          case other        => other
        }
    }

    @scala.annotation.tailrec
    def pick(taken: Set[String]): Result[String] = {
      val namespace = MultiDocumentGraphBuilder.namespaceFor(source.id, taken)
      val ids = doc.chunks.flatMap(chunk => SourceTrackedGraph.namespaced(chunk, namespace).nodes.keys).distinct.toList
      inUse(ids) match {
        case Right(true)  => pick(taken ++ ids)
        case Right(false) => Right(namespace)
        case Left(error)  => Left(error)
      }
    }

    pick(taken)
  }

  /**
   * Writes to the store, if there is one, every node and edge the documents in `documentIds` contributed, with its
   * sources, and the ends of those edges (#2979). An element the store already holds keeps the sources and the
   * properties it has there, the new ones added, so a write never drops another document's provenance. A stored
   * element with no recorded provenance was written by hand and is left exactly as it is (#2980): stamping it would
   * let a later `removeDocument` delete it. Entity linking may still attach a document's edges to such a node.
   */
  private def persist(extraction: GraphExtraction, documentIds: Set[String]): Result[Unit] =
    store.fold[Result[Unit]](Right(())) { target =>
      val tracked = extraction.graph
      val written = documentIds.intersect(tracked.sources.map(_.id).toSet)
      val stamped = tracked.stamped
      val edges   = stamped.edges.filter(e => tracked.edgeSources.getOrElse(e.key, Set.empty).exists(written.contains))
      val nodeIds = (stamped.nodes.keysIterator.filter { id =>
        tracked.nodeSources.getOrElse(id, Set.empty).exists(written.contains)
      } ++ edges.iterator.flatMap(e => Iterator(e.source, e.target))).toVector.distinct.sorted
      def each[A, B](items: Seq[A])(f: A => Result[B]): Result[Vector[B]] =
        items.foldLeft[Result[Vector[B]]](Right(Vector.empty))((acc, a) => acc.flatMap(done => f(a).map(done :+ _)))
      if (nodeIds.isEmpty) Right(())
      else
        for {
          nodes <- each(nodeIds.flatMap(stamped.nodes.get)) { node =>
            target
              .getNode(node.id)
              .map(stored => stored.fold(node)(MultiDocumentGraphBuilder.keepingUntracked(_, node)))
          }
          stored <- each(edges.map(_.source).distinct)(id => target.getNeighbors(id, Direction.Outgoing))
          storedEdges = stored.flatten.map(p => p.edge.key -> p.edge).toMap
          combinedEdges = edges.map(e =>
            storedEdges.get(e.key).fold(e)(MultiDocumentGraphBuilder.keepingUntracked(_, e))
          )
          _ <- target.upsertAll(Graph(nodes.map(n => n.id -> n).toMap, combinedEdges))
        } yield ()
    }

  private def linked(
    tracked: SourceTrackedGraph,
    base: SourceTrackedGraph
  ): Result[(SourceTrackedGraph, LinkingReport)] =
    if (config.enableEntityLinking) {
      // The existing graph's ids stay canonical, so adding documents never renames a node already built (#2967)
      entityLinkerInstance.linkTrackedWithReport(tracked, preferredIds = base.graph.nodes.keySet)
    } else {
      Right((tracked, LinkingReport.empty))
    }

  /**
   * Runs coreference resolution if enabled.
   */
  private def resolveCoref(text: String): Result[String] =
    if (config.enableCoreference) {
      coreferenceResolver.resolve(text)
    } else {
      Right(text)
    }

  /**
   * Runs schema-guided or free-form extraction based on configuration.
   */
  private def extractGraph(text: String): Result[ParsedGraph] =
    config.schema match {
      case Some(schema) => schemaExtractor.extractParsed(text, schema)
      case None         => freeFormExtractor.extractParsed(text)
    }

  /**
   * Validates the extracted graph against the schema if one is configured, returning the valid graph and the result.
   * When no schema is configured, the graph passes through unchanged.
   */
  private def validateGraph(graph: Graph): (Graph, Option[ValidationResult]) =
    config.schema match {
      case Some(schema) =>
        val validator = new SchemaValidator(schema)
        val result    = validator.validate(graph)
        if (result.violations.nonEmpty) {
          logger.warn(
            s"Schema validation found ${result.violations.size} violation(s): " +
              result.violations.take(3).map(_.description).mkString("; ")
          )
        }
        if (result.outOfSchemaNodes.nonEmpty) {
          logger.info(
            s"${result.outOfSchemaNodes.size} out-of-schema node(s) " +
              s"${if (schema.allowOutOfSchema) "kept" else "dropped"}"
          )
        }
        (result.validGraph, Some(result))
      case None => (graph, None)
    }
}

private[knowledgegraph] object MultiDocumentGraphBuilder {

  /**
   * The namespace for a document's node ids: its id, or the first `<id>#n` (from 2) under which none of `taken` lies,
   * so a new version never reuses the id of an old version's node that survived its removal (#2979).
   */
  def namespaceFor(documentId: String, taken: Set[String]): String = {
    def free(ns: String): Boolean = !taken.exists(_.startsWith(s"${ns}__"))
    if (free(documentId)) documentId
    else Iterator.from(2).map(n => s"$documentId#$n").find(free).getOrElse(documentId)
  }

  /** A stored node with a new version written over it: properties merged, the new ones winning; sources combined. */
  def combined(stored: Node, fresh: Node): Node =
    DocumentProvenance.withSources(
      fresh.copy(properties = stored.properties ++ fresh.properties),
      DocumentProvenance.sources(stored) ++ DocumentProvenance.sources(fresh)
    )

  private def keepingUntracked(stored: Node, fresh: Node): Node =
    if (DocumentProvenance.isTracked(stored.properties)) combined(stored, fresh) else stored

  private def keepingUntracked(stored: Edge, fresh: Edge): Edge =
    if (DocumentProvenance.isTracked(stored.properties)) combined(stored, fresh) else stored

  /** A stored edge with a new version written over it, as [[combined]] combines nodes. */
  def combined(stored: Edge, fresh: Edge): Edge =
    DocumentProvenance.withSources(
      fresh.copy(properties = stored.properties ++ fresh.properties),
      DocumentProvenance.sources(stored) ++ DocumentProvenance.sources(fresh)
    )
}
