package org.llm4s.knowledgegraph.graphrag

import org.llm4s.error.{ ConfigurationError, ProcessingError, ValidationError }
import org.llm4s.knowledgegraph.storage.GraphStore
import org.llm4s.knowledgegraph.{ Edge, Graph, Node, PromptFence }
import org.llm4s.llmconnect.utils.CodePointBoundary
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.{ CompletionOptions, Conversation, SystemMessage, UserMessage }
import org.llm4s.rag.BoundedParallel
import org.llm4s.types.Result
import org.llm4s.vectorstore.HybridSearchResult
import org.slf4j.{ Logger, LoggerFactory }

import java.util.concurrent.atomic.AtomicBoolean
import scala.collection.concurrent.TrieMap
import scala.collection.mutable

/**
 * GraphRAG settings.
 *
 * Build one with `GraphRAGConfig(...)` and named arguments, or with [[GraphRAGConfig.create]] to have it checked at
 * once, and change it with the `with*` setters; the constructor and `copy` are private, so a new field never breaks
 * callers. An invalid configuration never throws: [[validate]] returns a `Left`, and so does every `GraphRAG` call
 * made with one (#2982).
 *
 * @param maxCommunityLevels The most levels of the community hierarchy; at least 1
 * @param communityIterations Label-propagation iterations per level; at least 1
 * @param minCommunitySize The smallest community that is summarised; at least 1
 * @param globalTopCommunities How many communities a global search reads; at least 1
 * @param localTraversalDepth How far a local search walks from its seeds; at least 1
 * @param hybridVectorWeight The vector score's weight in a hybrid search; finite and not negative
 * @param hybridGraphWeight The graph score's weight in a hybrid search; finite and not negative, and not 0 with the vector weight
 * @param routeToHybrid Let `GraphRAG.route` choose Hybrid for a question that is not broad when the caller can run a
 *                      vector search, as `RAG.queryWithGraphRAG` can. Off by default, because it adds a query
 *                      embedding and a vector search to each such question (#3336).
 * @param summaryConcurrency The most community summaries asked of the model at once; at least 1 (#2981)
 * @param summaryStore Where summaries are kept beyond one `GraphRAG`, such as `CommunitySummaryStore.json(path)`, so a
 *                     restart reuses them; `None` keeps them in the `GraphRAG` instance only (#2981)
 */
final case class GraphRAGConfig private (
  maxCommunityLevels: Int,
  communityIterations: Int,
  minCommunitySize: Int,
  globalTopCommunities: Int,
  localTraversalDepth: Int,
  hybridVectorWeight: Double,
  hybridGraphWeight: Double,
  routeToHybrid: Boolean,
  summaryConcurrency: Int,
  summaryStore: Option[CommunitySummaryStore]
) {

  def withMaxCommunityLevels(maxCommunityLevels: Int): GraphRAGConfig = copy(maxCommunityLevels = maxCommunityLevels)

  def withCommunityIterations(communityIterations: Int): GraphRAGConfig =
    copy(communityIterations = communityIterations)

  def withMinCommunitySize(minCommunitySize: Int): GraphRAGConfig = copy(minCommunitySize = minCommunitySize)

  def withGlobalTopCommunities(globalTopCommunities: Int): GraphRAGConfig =
    copy(globalTopCommunities = globalTopCommunities)

  def withLocalTraversalDepth(localTraversalDepth: Int): GraphRAGConfig =
    copy(localTraversalDepth = localTraversalDepth)

  def withHybridVectorWeight(hybridVectorWeight: Double): GraphRAGConfig = copy(hybridVectorWeight = hybridVectorWeight)

  def withHybridGraphWeight(hybridGraphWeight: Double): GraphRAGConfig = copy(hybridGraphWeight = hybridGraphWeight)

  def withRouteToHybrid(routeToHybrid: Boolean): GraphRAGConfig = copy(routeToHybrid = routeToHybrid)

  def withSummaryConcurrency(summaryConcurrency: Int): GraphRAGConfig = copy(summaryConcurrency = summaryConcurrency)

  def withSummaryStore(summaryStore: CommunitySummaryStore): GraphRAGConfig = copy(summaryStore = Some(summaryStore))

  def withSummaryStore(summaryStore: Option[CommunitySummaryStore]): GraphRAGConfig = copy(summaryStore = summaryStore)

  /** This configuration, or a `ValidationError` naming the first field out of range. */
  def validate: Result[GraphRAGConfig] = {
    def atLeastOne(field: String, value: Int): Option[ValidationError] =
      Option.when(value < 1)(ValidationError(field, s"must be at least 1, was $value"))
    def finiteNotNegative(field: String, value: Double): Option[ValidationError] =
      Option.when(!(value >= 0.0) || value.isInfinite)(
        ValidationError(field, s"must be a finite number of at least 0, was $value")
      )
    atLeastOne("maxCommunityLevels", maxCommunityLevels)
      .orElse(atLeastOne("communityIterations", communityIterations))
      .orElse(atLeastOne("minCommunitySize", minCommunitySize))
      .orElse(atLeastOne("globalTopCommunities", globalTopCommunities))
      .orElse(atLeastOne("localTraversalDepth", localTraversalDepth))
      .orElse(atLeastOne("summaryConcurrency", summaryConcurrency))
      .orElse(finiteNotNegative("hybridVectorWeight", hybridVectorWeight))
      .orElse(finiteNotNegative("hybridGraphWeight", hybridGraphWeight))
      .orElse(
        Option.when(hybridVectorWeight + hybridGraphWeight <= 0.0)(
          ValidationError("hybridGraphWeight", "hybridVectorWeight and hybridGraphWeight cannot both be 0")
        )
      )
      .toLeft(this)
  }
}

object GraphRAGConfig {

  /** Creates a [[GraphRAGConfig]], unchecked; `GraphRAG` checks it. Named arguments are the supported way. */
  def apply(
    maxCommunityLevels: Int = 3,
    communityIterations: Int = 8,
    minCommunitySize: Int = 2,
    globalTopCommunities: Int = 4,
    localTraversalDepth: Int = 2,
    hybridVectorWeight: Double = 0.6,
    hybridGraphWeight: Double = 0.4,
    routeToHybrid: Boolean = false,
    summaryConcurrency: Int = 4,
    summaryStore: Option[CommunitySummaryStore] = None
  ): GraphRAGConfig =
    new GraphRAGConfig(
      maxCommunityLevels,
      communityIterations,
      minCommunitySize,
      globalTopCommunities,
      localTraversalDepth,
      hybridVectorWeight,
      hybridGraphWeight,
      routeToHybrid,
      summaryConcurrency,
      summaryStore
    )

  /** [[apply]], validated: the configuration, or a `ValidationError` naming the first field out of range. */
  def create(
    maxCommunityLevels: Int = 3,
    communityIterations: Int = 8,
    minCommunitySize: Int = 2,
    globalTopCommunities: Int = 4,
    localTraversalDepth: Int = 2,
    hybridVectorWeight: Double = 0.6,
    hybridGraphWeight: Double = 0.4,
    routeToHybrid: Boolean = false,
    summaryConcurrency: Int = 4,
    summaryStore: Option[CommunitySummaryStore] = None
  ): Result[GraphRAGConfig] =
    apply(
      maxCommunityLevels,
      communityIterations,
      minCommunitySize,
      globalTopCommunities,
      localTraversalDepth,
      hybridVectorWeight,
      hybridGraphWeight,
      routeToHybrid,
      summaryConcurrency,
      summaryStore
    ).validate
}

final case class GraphCommunity(
  id: String,
  level: Int,
  nodeIds: Set[String],
  edgeCount: Int,
  parentCommunityId: Option[String] = None,
  summary: Option[String] = None
)

final case class GraphCommunityHierarchy(levels: Vector[Vector[GraphCommunity]]) {
  def allCommunities: Vector[GraphCommunity] = levels.flatten
  def topLevel: Vector[GraphCommunity]       = levels.lastOption.getOrElse(Vector.empty)
}

sealed trait GraphRAGMode
object GraphRAGMode {
  case object Global extends GraphRAGMode
  case object Local  extends GraphRAGMode
  case object Hybrid extends GraphRAGMode
}

final case class GraphGlobalSearchResult(
  query: String,
  answer: String,
  rankedCommunities: Seq[(GraphCommunity, Double)],
  partialAnswers: Seq[(String, String)]
)

final case class GraphLocalSearchResult(
  query: String,
  answer: String,
  seedNodeIds: Seq[String],
  visitedNodeIds: Seq[String],
  supportingCommunities: Seq[GraphCommunity]
)

final case class GraphHybridHit(
  node: Node,
  score: Double,
  vectorScore: Double,
  graphScore: Double
)

final case class GraphHybridSearchResult(
  query: String,
  answer: String,
  seedNodeIds: Seq[String],
  hits: Seq[GraphHybridHit],
  communities: Seq[GraphCommunity] = Seq.empty
)

final case class GraphRAGAnswer(
  query: String,
  mode: GraphRAGMode,
  answer: String,
  communityIds: Seq[String],
  nodeIds: Seq[String]
)

/**
 * GraphRAG pipeline: hierarchical community detection, LLM summaries,
 * global and local graph retrieval, and hybrid vector+graph retrieval.
 *
 * GraphRAG only reads `graphStore`. Communities are held by this instance, so every node and edge in the store is the
 * caller's data, whatever its label or id, and other readers of the store see the same graph before and after a
 * query (#2965).
 *
 * Summaries are made when first needed, and kept (#2981). Call [[summarizeCommunities]] at ingest time to summarise every
 * community before the first query, or let each query summarise only what it reads: a Global search every community,
 * a Local or Hybrid search only the communities it sends to the model. At most `GraphRAGConfig.summaryConcurrency`
 * summaries are asked of the model at once. Each summary is kept as soon as it is made, so a failure part way loses
 * nothing already made and the next call resumes; a blank summary counts as made. With `GraphRAGConfig.summaryStore`
 * the summaries are also written there, under a hash of each community's content, and read back by any `GraphRAG` given the same
 * store, so a restart pays only for the communities that changed. Concurrent callers share one summarisation.
 *
 * @param graphStore The graph, read and never written
 * @param llmClient The model that summarises communities and answers questions
 * @param config The settings, `summaryStore` among them
 */
final class GraphRAG(
  graphStore: GraphStore,
  llmClient: LLMClient,
  config: GraphRAGConfig = GraphRAGConfig()
) {

  private val summaryStore: Option[CommunitySummaryStore] = config.summaryStore

  @volatile private var communitiesCache: Option[GraphRAG.Communities] = None
  @volatile private var graphCache: Option[Graph]                      = None

  /** Summaries by community key, blank ones included. A `forceRefresh` keeps them: a changed community has a new key. */
  private val summaries = TrieMap.empty[String, String]

  /** Summaries not yet written to `summaryStore`; the next call that summarises writes them first. */
  private val unsaved = TrieMap.empty[String, String]

  /** Held while the graph is loaded, communities are built or summarised, so concurrent callers do each once. */
  private val buildLock = new Object

  /** The community hierarchy, without the summaries the model makes. */
  def detectCommunities(forceRefresh: Boolean = false): Result[GraphCommunityHierarchy] =
    communitiesOf(forceRefresh).map(_.hierarchy)

  /**
   * Summarises every community not yet summarised and returns the hierarchy with every summary: the step to run at
   * ingest time, so that no query waits for summaries (#2981).
   *
   * It resumes. Summaries made earlier by this instance, by a query, or read from `summaryStore` are reused; a failure
   * part way returns the first error and keeps every summary made, so calling it again asks the model only for the
   * rest. Unlike a query, which goes on without the summary store when the store fails, this returns the store's error.
   *
   * @param forceRefresh Reload the graph and detect the communities again first; the summary of a community whose
   *                     members and their content are unchanged is reused
   */
  def summarizeCommunities(forceRefresh: Boolean = false): Result[GraphCommunityHierarchy] =
    for {
      communities <- communitiesOf(forceRefresh)
      _           <- ensureSummaries(communities, communities.hierarchy.allCommunities, strict = true)
    } yield withSummaries(communities)

  def globalSearch(query: String, topK: Int = config.globalTopCommunities): Result[GraphGlobalSearchResult] =
    for {
      communities <- communitiesOf(forceRefresh = false)
      _           <- ensureSummaries(communities, communities.hierarchy.allCommunities, strict = false)
      scored = withSummaries(communities).allCommunities
        .filter(_.summary.exists(_.trim.nonEmpty))
        .map(c => c -> GraphRAG.lexicalScore(query, c.summary.getOrElse("")))
        .sortBy { case (_, score) => -score }
      ranked = {
        val positive = scored.filter(_._2 > 0.0).take(topK)
        if (positive.nonEmpty) positive else scored.take(topK)
      }
      _ <-
        if (ranked.nonEmpty) Right(())
        else {
          Left(
            ProcessingError(
              "global_search_no_relevant_communities",
              "No community summaries available for global search"
            )
          )
        }
      partials <- GraphRAG.mapPartials(query, ranked, llmClient)
      answer   <- GraphRAG.reducePartials(query, partials, llmClient)
    } yield GraphGlobalSearchResult(query, answer, ranked, partials)

  def localSearch(query: String, maxDepth: Int = config.localTraversalDepth): Result[GraphLocalSearchResult] =
    for {
      communities <- communitiesOf(forceRefresh = false)
      graph = communities.graph
      seeds = GraphRAG.findSeedNodes(query, graph).take(3).map(_.id)
      _ <-
        if (seeds.nonEmpty) Right(())
        else Left(ProcessingError("local_search_no_seeds", "No seed entities were found for local search"))
      depths  = GraphRAG.traverseWithDepth(graph, seeds.toSet, maxDepth)
      ordered = GraphRAG.orderByDepth(depths, seeds)
      _ <-
        if (ordered.nonEmpty) Right(())
        else
          Left(ProcessingError("local_search_no_traversal", "No traversable neighborhood found for local search seeds"))
      traversal = ordered.toSet
      chosen = communities.hierarchy.allCommunities
        .filter(c => c.nodeIds.exists(traversal.contains))
        .sortBy(c => -c.nodeIds.count(traversal.contains))
        .take(config.globalTopCommunities)
      // only the communities this answer reads are summarised
      _ <- ensureSummaries(communities, chosen, strict = false)
      supportingCommunities = chosen.map(withSummary(communities, _))
      answer <- GraphRAG.answerLocal(query, graph, seeds, ordered, depths, supportingCommunities, llmClient)
    } yield GraphLocalSearchResult(
      query = query,
      answer = answer,
      seedNodeIds = seeds,
      visitedNodeIds = ordered,
      supportingCommunities = supportingCommunities
    )

  def hybridSearch(
    query: String,
    vectorResults: Seq[HybridSearchResult],
    maxDepth: Int = config.localTraversalDepth
  ): Result[GraphHybridSearchResult] =
    for {
      communities <- communitiesOf(forceRefresh = false)
      graph    = communities.graph
      seedIds  = GraphRAG.resolveSeedsFromVector(vectorResults, graph)
      expanded = GraphRAG.traverseWithDepth(graph, seedIds, maxDepth)
      hits     = GraphRAG.rankHybridHits(graph, expanded, vectorResults, config)
      hitIds   = hits.map(_.node.id).toSet
      chosen = communities.hierarchy.allCommunities
        .filter(c => c.nodeIds.exists(hitIds.contains))
        .sortBy(c => -c.nodeIds.count(hitIds.contains))
        .take(config.globalTopCommunities)
      _ <- ensureSummaries(communities, chosen, strict = false)
      used = chosen.map(withSummary(communities, _))
      answer <- GraphRAG.answerHybrid(query, graph, hits, vectorResults, used, llmClient)
    } yield GraphHybridSearchResult(query, answer, seedIds.toSeq.sorted, hits, used)

  /**
   * Chooses Global or Local for a query from the graph alone: Global for a broad question ("overall", "themes",
   * "summarize", ...) or one that names no entity of the graph, Local when a whole word of the query matches a node.
   * It never returns Hybrid, which needs vector results; `route(query, vectorSearchAvailable = true)` may (#3336).
   */
  def route(query: String): Result[GraphRAGMode] = route(query, vectorSearchAvailable = false)

  /**
   * Chooses a mode for a query, as `route(query)` does, except that with
   * `GraphRAGConfig.routeToHybrid` set and a vector search available it returns Hybrid for every question that is
   * not broad, rather than Local or the Global fallback: Hybrid seeds from the vector results as well as the graph,
   * so it can answer a question that names no node. Broad questions stay Global.
   *
   * Hybrid is opt-in because it adds a query embedding and a vector search to every such question (#3336). Without
   * the setting, or with `vectorSearchAvailable = false`, this never returns Hybrid: [[answer]] runs Hybrid when it
   * is given vector results, and `RAG.queryWithGraphRAGMode(question, GraphRAGMode.Hybrid)` runs it explicitly.
   * `RAG.queryWithGraphRAG` passes `vectorSearchAvailable = true`.
   *
   * @param query The question
   * @param vectorSearchAvailable Whether the caller can run a vector search for the question if Hybrid is chosen
   */
  def route(query: String, vectorSearchAvailable: Boolean): Result[GraphRAGMode] =
    loadBaseGraph().map { graph =>
      val broadIndicators =
        Set("overall", "themes", "theme", "across", "summarize", "summary", "landscape", "big picture")
      val q              = query.toLowerCase(java.util.Locale.ROOT)
      val hasBroadIntent = broadIndicators.exists(indicator => q.contains(indicator))
      if (hasBroadIntent) GraphRAGMode.Global
      else if (config.routeToHybrid && vectorSearchAvailable) GraphRAGMode.Hybrid
      else if (GraphRAG.findSeedNodes(query, graph).nonEmpty) GraphRAGMode.Local
      else GraphRAGMode.Global
    }

  def answer(
    query: String,
    vectorResults: Seq[HybridSearchResult] = Seq.empty
  ): Result[GraphRAGAnswer] =
    if (vectorResults.nonEmpty) {
      hybridSearch(query, vectorResults).map { hybrid =>
        GraphRAGAnswer(
          query = query,
          mode = GraphRAGMode.Hybrid,
          answer = hybrid.answer,
          communityIds = hybrid.communities.map(_.id),
          nodeIds = hybrid.hits.map(_.node.id)
        )
      }
    } else {
      route(query).flatMap {
        case GraphRAGMode.Global =>
          globalSearch(query).map { global =>
            GraphRAGAnswer(
              query = query,
              mode = GraphRAGMode.Global,
              answer = global.answer,
              communityIds = global.rankedCommunities.map(_._1.id),
              nodeIds = Seq.empty
            )
          }
        case GraphRAGMode.Local =>
          localSearch(query).map { local =>
            GraphRAGAnswer(
              query = query,
              mode = GraphRAGMode.Local,
              answer = local.answer,
              communityIds = local.supportingCommunities.map(_.id),
              nodeIds = local.visitedNodeIds
            )
          }
        case GraphRAGMode.Hybrid =>
          Left(ConfigurationError("Hybrid mode requires vector results"))
      }
    }

  // Every query loads the graph first, so an invalid configuration is a Left from each, never an exception (#2982)
  private def loadBaseGraph(): Result[Graph] =
    graphCache match {
      case Some(g) => Right(g)
      case None =>
        config.validate.flatMap { _ =>
          buildLock.synchronized {
            graphCache match {
              case Some(g) => Right(g)
              case None =>
                graphStore.loadAll().map { graph =>
                  graphCache = Some(graph)
                  graph
                }
            }
          }
        }
    }

  private def communitiesOf(forceRefresh: Boolean): Result[GraphRAG.Communities] =
    communitiesCache match {
      case Some(c) if !forceRefresh => Right(c)
      case _ =>
        buildLock.synchronized {
          communitiesCache match {
            case Some(c) if !forceRefresh => Right(c)
            case _ =>
              if (forceRefresh) graphCache = None
              loadBaseGraph().map { graph =>
                val hierarchy   = GraphRAG.buildHierarchy(graph, config)
                val communities = GraphRAG.Communities(graph, hierarchy, GraphRAG.summaryKeys(graph, hierarchy))
                communitiesCache = Some(communities)
                communities
              }
          }
        }
    }

  private def withSummaries(communities: GraphRAG.Communities): GraphCommunityHierarchy =
    GraphCommunityHierarchy(communities.hierarchy.levels.map(_.map(withSummary(communities, _))))

  private def withSummary(communities: GraphRAG.Communities, community: GraphCommunity): GraphCommunity =
    if (community.summary.isDefined) community
    else community.copy(summary = communities.keys.get(community.id).flatMap(summaries.get))

  /** The keys and communities among `wanted` with no summary yet, one community per key. */
  private def missingSummaries(
    communities: GraphRAG.Communities,
    wanted: Seq[GraphCommunity]
  ): Seq[(String, GraphCommunity)] =
    wanted
      .filter(_.summary.isEmpty)
      .flatMap(c => communities.keys.get(c.id).map(_ -> c))
      .distinctBy(_._1)
      .filterNot { case (key, _) => summaries.contains(key) }

  /**
   * Makes the summaries of `wanted` that are missing: from `summaryStore` when it holds them, else from the model.
   * With `strict` false a failure of `summaryStore` is logged and the call goes on without it.
   */
  private def ensureSummaries(
    communities: GraphRAG.Communities,
    wanted: Seq[GraphCommunity],
    strict: Boolean
  ): Result[Unit] =
    if (missingSummaries(communities, wanted).isEmpty && unsaved.isEmpty) Right(())
    else
      buildLock.synchronized {
        for {
          _ <- storeCall(strict, "write", saveUnsaved())
          _ <- storeCall(strict, "read", readStored(missingSummaries(communities, wanted).map(_._1).toSet))
          _ <- summarise(communities.graph, missingSummaries(communities, wanted).toList, strict)
        } yield ()
      }

  /** Summarises `todo` in batches, keeping each batch's summaries before the next starts; stops after a failure. */
  @scala.annotation.tailrec
  private def summarise(graph: Graph, todo: List[(String, GraphCommunity)], strict: Boolean): Result[Unit] =
    if (todo.isEmpty) Right(())
    else {
      val (batch, rest) = todo.splitAt(math.max(config.summaryConcurrency, GraphRAG.MinSummaryBatch))
      // after a failure, such as a rate limit, no further call of the batch is started: None is "not started"
      val failed = new AtomicBoolean(false)
      val outcome = BoundedParallel.map(batch, config.summaryConcurrency, "graphrag-community-summary") {
        case (_, community) =>
          if (failed.get()) Right(None)
          else {
            val summary = GraphRAG.summarizeCommunity(graph, community, llmClient)
            if (summary.isLeft) failed.set(true)
            summary.map(Some(_))
          }
      } { case ((_, community), t) =>
        failed.set(true)
        ProcessingError("community_summary", s"summarising community ${community.id} threw", Some(t))
      }
      outcome match {
        case Left(cancelled) => Left(cancelled)
        case Right(results) =>
          val made = batch.zip(results).collect { case ((key, _), Right(Some(summary))) => key -> summary }
          summaries.addAll(made)
          if (summaryStore.isDefined) unsaved.addAll(made)
          val saved    = storeCall(strict, "write", saveUnsaved())
          val failures = results.collect { case Left(error) => error }
          failures.headOption match {
            case Some(first) =>
              val notStarted = results.count(_ == Right(None)) + rest.size
              GraphRAG.logger.warn(
                s"GraphRAG: ${failures.size} community summaries failed and $notStarted were not started; " +
                  s"${summaries.size} are kept and the next call resumes. First failure: ${first.message}"
              )
              Left(first)
            case None =>
              saved match {
                case Left(error) => Left(error)
                case Right(_)    => summarise(graph, rest, strict)
              }
          }
      }
    }

  private def readStored(keys: Set[String]): Result[Unit] =
    summaryStore match {
      case Some(store) if keys.nonEmpty => store.get(keys).map(found => summaries.addAll(found): Unit)
      case _                            => Right(())
    }

  private def saveUnsaved(): Result[Unit] =
    summaryStore match {
      case Some(store) if unsaved.nonEmpty =>
        val pending = unsaved.readOnlySnapshot().toMap
        store.putAll(pending).map(_ => pending.keys.foreach(unsaved.remove))
      case _ => Right(())
    }

  /** A store failure: returned when `strict`, else logged, as the summaries stay in this instance. */
  private def storeCall(strict: Boolean, action: String, result: Result[Unit]): Result[Unit] =
    result match {
      case Left(error) if !strict =>
        GraphRAG.logger.warn(
          s"GraphRAG: could not $action community summaries; going on without the store: ${error.message}"
        )
        Right(())
      case other => other
    }
}

private[graphrag] object GraphRAG {

  private val SummaryModelTemp       = CompletionOptions(temperature = Some(0.0), maxTokens = Some(512))
  private val AnswerModelTemp        = CompletionOptions(temperature = Some(0.0), maxTokens = Some(1024))
  private val NamePropertyKeys       = Seq("name", "title", "entity", "id")
  private val ProvenancePropertyKeys = Seq("source", "docId", "documentId", "path")
  private val EntityMetadataKeys     = Seq("entityId", "entity", "entity_id", "nodeId")
  private val UnclusteredKey         = "__small_merged__"

  private[graphrag] val logger: Logger = LoggerFactory.getLogger(classOf[GraphRAG])

  /** A summarisation batch: its summaries are kept, and written to the store, before the next batch starts. */
  private[graphrag] val MinSummaryBatch = 32

  /** Part of every community key: changing what a summary is made from changes this, so no old summary is reused. */
  private val SummaryKeyVersion = "llm4s-graphrag-community-summary-v1"

  /** The graph a hierarchy was built from, the hierarchy, and the key of each community the model summarises. */
  final private[graphrag] case class Communities(
    graph: Graph,
    hierarchy: GraphCommunityHierarchy,
    keys: Map[String, String]
  )

  /** The key of each community the model summarises, by community id; the unclustered lump has none. */
  def summaryKeys(graph: Graph, hierarchy: GraphCommunityHierarchy): Map[String, String] = {
    val outgoing = graph.edges.groupBy(_.source)
    hierarchy.allCommunities.collect {
      case c if c.summary.isEmpty => c.id -> communityKey(graph, c.nodeIds, outgoing)
    }.toMap
  }

  /**
   * A SHA-256 of the members, their labels and properties, and the edges among them, in a canonical order: the same
   * for the same content, whatever the community's id or level (#2981).
   */
  def communityKey(graph: Graph, nodeIds: Set[String], outgoing: Map[String, List[Edge]]): String = {
    val members = nodeIds.toSeq.sorted
    val nodes =
      members.flatMap(graph.nodes.get).map(n => ujson.Arr(n.id, n.label, canonical(ujson.Obj.from(n.properties))))
    val edges = members
      .flatMap(id => outgoing.getOrElse(id, Nil))
      .filter(e => nodeIds.contains(e.target))
      .map(e => (e.source, e.relationship, e.target, canonical(ujson.Obj.from(e.properties)).render()))
      .sorted
      .map { case (source, relationship, target, properties) => ujson.Arr(source, relationship, target, properties) }
    val content = ujson.Arr(SummaryKeyVersion, ujson.Arr.from(nodes), ujson.Arr.from(edges)).render()
    org.llm4s.util.Hex.sha256(content)
  }

  /** `value` with the keys of every object in it sorted. */
  private def canonical(value: ujson.Value): ujson.Value =
    value match {
      case o: ujson.Obj => ujson.Obj.from(o.value.toSeq.sortBy(_._1).map { case (k, v) => k -> canonical(v) })
      case a: ujson.Arr => ujson.Arr.from(a.value.map(canonical))
      case other        => other
    }

  /** Nodes and relationships sent in a Local or Hybrid prompt. */
  private val MaxPromptNodes = 30
  private val MaxPromptEdges = 40

  /** Hybrid prompt bounds: the hits and passages shown, and the characters of each. */
  private val MaxHybridHits      = 10
  private val MaxHybridPassages  = 10
  private val MaxPassageChars    = 1200
  private val MaxPropertyChars   = 300
  private val MaxNodeLineChars   = 1000
  private val MaxUnclusteredList = 25

  /** Query and node tokens shorter than this never match. */
  private val MinTokenLength = 2

  /** Seed weights: a token of the node's name counts above one of its id, which counts above any other property. */
  private val NameTokenWeight     = 3
  private val IdTokenWeight       = 2
  private val PropertyTokenWeight = 1

  private val Stopwords: Set[String] = (
    "a about above after again against all also am an and any are as at be because been before being " +
      "below between both but by can could did do does doing done down during each else even ever every few " +
      "for from further get give go had has have having he her here hers herself him himself his how i if " +
      "in into is it its itself just know let like many may me might more most much must my myself no nor " +
      "not now of off on once one only or other our ours ourselves out over own please same say shall she " +
      "should show so some such tell than that the their theirs them themselves then there these they thing " +
      "things this those through to too under until up us very was we were what when where which while who " +
      "whom whose why will with would you your yours yourself yourselves"
  ).split(' ').toSet

  def buildHierarchy(graph: Graph, config: GraphRAGConfig): GraphCommunityHierarchy = {
    if (graph.nodes.isEmpty) {
      return GraphCommunityHierarchy(Vector(Vector.empty))
    }

    var levels = Vector.empty[Vector[GraphCommunity]]

    val level0Assignment = labelPropagationPartition(
      nodeIds = graph.nodes.keySet,
      adjacency = buildAdjacency(graph),
      iterations = config.communityIterations
    )

    var currentLevelCommunities = buildCommunitiesForLevel(
      graph = graph,
      level = 0,
      assignment = level0Assignment,
      minCommunitySize = config.minCommunitySize
    )

    levels = levels :+ currentLevelCommunities

    var level = 1
    while (level < config.maxCommunityLevels && currentLevelCommunities.size > 1) {
      val parentAssignmentTemp = labelPropagationPartition(
        nodeIds = currentLevelCommunities.map(_.id).toSet,
        adjacency = buildCommunityAdjacency(graph, currentLevelCommunities),
        iterations = config.communityIterations
      )

      val distinctParents = parentAssignmentTemp.values.toSet
      if (distinctParents.size == currentLevelCommunities.size) {
        level = config.maxCommunityLevels
      } else {
        val parentIdRemap = distinctParents.toSeq.sorted.zipWithIndex.map { case (rawId, idx) =>
          rawId -> s"L$level-C$idx"
        }.toMap

        val updatedPrevLevel = currentLevelCommunities.map { community =>
          community.copy(parentCommunityId = Some(parentIdRemap(parentAssignmentTemp(community.id))))
        }
        levels = levels.dropRight(1) :+ updatedPrevLevel

        val grouped = currentLevelCommunities.groupBy(c => parentIdRemap(parentAssignmentTemp(c.id)))
        val nextLevel = grouped.toSeq
          .sortBy(_._1)
          .map { case (communityId, children) =>
            val nodeIds   = children.flatMap(_.nodeIds).toSet
            val edgeCount = graph.edges.count(e => nodeIds.contains(e.source) && nodeIds.contains(e.target))
            GraphCommunity(
              id = communityId,
              level = level,
              nodeIds = nodeIds,
              edgeCount = edgeCount
            )
          }
          .toVector

        levels = levels :+ nextLevel
        currentLevelCommunities = nextLevel
        level += 1
      }
    }

    GraphCommunityHierarchy(levels)
  }

  def mapPartials(
    query: String,
    rankedCommunities: Seq[(GraphCommunity, Double)],
    llmClient: LLMClient
  ): Result[Seq[(String, String)]] =
    rankedCommunities.foldLeft[Result[Seq[(String, String)]]](Right(Seq.empty)) { case (acc, (community, _)) =>
      for {
        done <- acc
        partial <- {
          val summary = community.summary.getOrElse("")
          val convo = Conversation(
            Seq(
              SystemMessage("Answer the question using only the provided community summary."),
              UserMessage(
                PromptFence.render(
                  "Answer the question in the block below from the community summary in the block after it.",
                  Seq("Question:" -> query, "Community summary:" -> summary),
                  closing = "Provide a concise partial answer grounded only in this summary."
                )
              )
            )
          )
          llmClient.complete(convo, AnswerModelTemp).map(_.content)
        }
      } yield done :+ (community.id -> partial)
    }

  def reducePartials(
    query: String,
    partials: Seq[(String, String)],
    llmClient: LLMClient
  ): Result[String] = {
    val combined = partials.map { case (id, partial) => s"[$id] $partial" }.mkString("\n")
    val convo = Conversation(
      Seq(
        SystemMessage("Synthesize a single coherent answer from partial answers."),
        UserMessage(
          PromptFence.render(
            "Answer the question in the block below from the partial answers in the block after it.",
            Seq("Question:" -> query, "Partial answers:" -> combined),
            closing = "Return one concise final answer."
          )
        )
      )
    )
    llmClient.complete(convo, AnswerModelTemp).map(_.content)
  }

  def answerLocal(
    query: String,
    graph: Graph,
    seedIds: Seq[String],
    orderedNodeIds: Seq[String],
    depths: Map[String, Int],
    communities: Seq[GraphCommunity],
    llmClient: LLMClient
  ): Result[String] = {
    // orderedNodeIds is seeds first, then by depth, so the cut keeps the nearest nodes
    val shown          = orderedNodeIds.flatMap(graph.nodes.get).take(MaxPromptNodes)
    val nodeLines      = shown.map(renderNode).mkString("\n")
    val edgeLines      = edgesAmong(graph, shown.map(_.id).toSet, depths).map(renderEdge).mkString("\n")
    val communityLines = communities.flatMap(_.summary).filter(_.trim.nonEmpty).take(8).mkString("\n\n")

    val convo = Conversation(
      Seq(
        SystemMessage("Answer the question using the local graph neighborhood context."),
        UserMessage(
          PromptFence.render(
            "Answer the question in the block below from the graph context in the blocks after it.",
            Seq(
              "Question:"            -> query,
              "Seed entities:"       -> seedIds.mkString(", "),
              "Nodes:"               -> nodeLines,
              "Relationships:"       -> edgeLines,
              "Community summaries:" -> communityLines
            ),
            closing = "Provide a concise answer grounded in this context."
          )
        )
      )
    )

    llmClient.complete(convo, AnswerModelTemp).map(_.content)
  }

  def answerHybrid(
    query: String,
    graph: Graph,
    hits: Seq[GraphHybridHit],
    vectorResults: Seq[HybridSearchResult],
    communities: Seq[GraphCommunity],
    llmClient: LLMClient
  ): Result[String] = {
    val passages = vectorResults
      .sortBy(r => -r.score)
      .take(MaxHybridPassages)
      .zipWithIndex
      .map { case (r, i) =>
        s"[${i + 1}] (${r.id}, score=${score(r.score)})\n${truncate(r.content.trim, MaxPassageChars)}"
      }
      .mkString("\n\n")
    val topHits = hits.take(MaxHybridHits)
    val nodeLines = topHits
      .map { hit =>
        s"${truncate(renderNodeDetailed(hit.node), MaxNodeLineChars)} " +
          s"(score=${score(hit.score)} vector=${score(hit.vectorScore)} graph=${score(hit.graphScore)})"
      }
      .mkString("\n")
    val edgeLines = edgesAmong(graph, topHits.map(_.node.id).toSet, Map.empty).map(renderEdge).mkString("\n")
    val summaries = communities.flatMap(_.summary).filter(_.trim.nonEmpty).take(8).mkString("\n\n")

    val convo = Conversation(
      Seq(
        SystemMessage("Answer the question using hybrid vector and graph evidence."),
        UserMessage(
          PromptFence.render(
            "Answer the question in the block below from the evidence in the blocks after it.",
            Seq(
              "Question:"            -> query,
              "Retrieved passages:"  -> passages,
              "Graph nodes:"         -> nodeLines,
              "Relationships:"       -> edgeLines,
              "Community summaries:" -> summaries
            ),
            closing = "Return a concise answer based on this evidence."
          )
        )
      )
    )
    llmClient.complete(convo, AnswerModelTemp).map(_.content)
  }

  def findSeedNodes(query: String, graph: Graph): Seq[Node] = {
    val tokens = tokenize(query)
    if (tokens.isEmpty) return Seq.empty

    val scored = graph.nodes.values.toSeq.flatMap { node =>
      val nameTokens =
        NamePropertyKeys.flatMap(node.properties.get).collect { case ujson.Str(s) => tokenize(s) }.flatten.toSet
      val idTokens = tokenize(node.id)
      val propTokens = node.properties
        .collect {
          case (k, ujson.Str(s)) if !NamePropertyKeys.contains(k) => tokenize(s)
        }
        .flatten
        .toSet
      // Each query word counts once per field kind, so a node repeating a word in many properties cannot outrank its name
      val score =
        NameTokenWeight * tokens.count(nameTokens.contains) +
          IdTokenWeight * tokens.count(idTokens.contains) +
          PropertyTokenWeight * tokens.count(propTokens.contains)
      if (score > 0) Some(node -> score) else None
    }

    scored.sortBy { case (node, score) => (-score, node.id) }.map(_._1)
  }

  /** Node ids seeds first, in the given seed order, then by depth and id. */
  def orderByDepth(depths: Map[String, Int], seedIds: Seq[String]): Seq[String] = {
    val seedRank = seedIds.zipWithIndex.toMap
    depths.toSeq
      .sortBy { case (id, depth) => (depth, seedRank.getOrElse(id, Int.MaxValue), id) }
      .map(_._1)
  }

  def traverseWithDepth(graph: Graph, seedIds: Set[String], maxDepth: Int): Map[String, Int] = {
    val adjacency = buildAdjacency(graph)
    val visited   = mutable.Map.empty[String, Int]
    val queue     = mutable.Queue.empty[(String, Int)]

    seedIds.filter(graph.nodes.contains).toSeq.sorted.foreach(id => queue.enqueue((id, 0)))

    while (queue.nonEmpty) {
      val (nodeId, depth) = queue.dequeue()
      if (!visited.contains(nodeId) || depth < visited(nodeId)) {
        visited.update(nodeId, depth)
        if (depth < maxDepth) {
          adjacency.getOrElse(nodeId, Set.empty).toSeq.sorted.foreach { neighbor =>
            if (!visited.contains(neighbor) || depth + 1 < visited(neighbor)) {
              queue.enqueue((neighbor, depth + 1))
            }
          }
        }
      }
    }

    visited.toMap
  }

  def resolveSeedsFromVector(
    vectorResults: Seq[HybridSearchResult],
    graph: Graph
  ): Set[String] = {
    val directIds = vectorResults
      .flatMap { res =>
        val metadata = res.metadata
        EntityMetadataKeys.flatMap(metadata.get)
      }
      .filter(graph.nodes.contains)
      .toSet

    if (directIds.nonEmpty) return directIds

    val provenanceMatches = vectorResults.flatMap { res =>
      val provenanceValues =
        ProvenancePropertyKeys.flatMap(res.metadata.get).map(_.toLowerCase(java.util.Locale.ROOT)).toSet
      graph.nodes.values
        .filter(node => provenanceValues.intersect(nodeProvenance(node)).nonEmpty)
        .map(_.id)
    }.toSet

    if (provenanceMatches.nonEmpty) return provenanceMatches

    val queryText = vectorResults.map(_.content).mkString(" ")
    findSeedNodes(queryText, graph).take(5).map(_.id).toSet
  }

  def rankHybridHits(
    graph: Graph,
    nodeDepths: Map[String, Int],
    vectorResults: Seq[HybridSearchResult],
    config: GraphRAGConfig
  ): Seq[GraphHybridHit] = {
    val maxDepthSeen = math.max(nodeDepths.values.foldLeft(0)(math.max), 1)
    val totalWeight  = config.hybridVectorWeight + config.hybridGraphWeight
    val evidence     = vectorResults.map(r => VectorEvidence(r))

    nodeDepths.toSeq
      .flatMap { case (nodeId, depth) =>
        graph.nodes.get(nodeId).map { node =>
          val vectorScore = nodeVectorScore(node, evidence)
          val graphScore  = 1.0 - (depth.toDouble / (maxDepthSeen + 1).toDouble)
          val combinedRaw = config.hybridVectorWeight * vectorScore + config.hybridGraphWeight * graphScore
          val combined    = combinedRaw / totalWeight
          GraphHybridHit(node = node, score = combined, vectorScore = vectorScore, graphScore = graphScore)
        }
      }
      .sortBy(hit => (-hit.score, hit.node.id))
  }

  /** A vector result's metadata and content, tokenised once for matching against every node. */
  final private case class VectorEvidence(
    score: Double,
    entityIds: Set[String],
    provenance: Set[String],
    contentTokens: Set[String]
  )

  private object VectorEvidence {
    def apply(r: HybridSearchResult): VectorEvidence =
      VectorEvidence(
        score = r.score,
        entityIds = EntityMetadataKeys.flatMap(r.metadata.get).toSet,
        provenance = ProvenancePropertyKeys.flatMap(r.metadata.get).map(_.toLowerCase(java.util.Locale.ROOT)).toSet,
        contentTokens = tokenize(r.content)
      )
  }

  /**
   * The best score of the vector results that name the node in their metadata, share its provenance, or mention its
   * name as whole words; 0 when none does.
   */
  private def nodeVectorScore(node: Node, evidence: Seq[VectorEvidence]): Double = {
    val provenance = nodeProvenance(node)
    val nameTokens = tokenize(displayName(node))
    val linked = evidence.filter { e =>
      e.entityIds.contains(node.id) ||
      e.provenance.exists(provenance.contains) ||
      (nameTokens.nonEmpty && nameTokens.forall(e.contentTokens.contains))
    }
    linked.map(_.score).foldLeft(0.0)(math.max)
  }

  /**
   * Where a node came from, lower-cased, to match a vector result's provenance metadata (its `docId` and the like):
   * its string [[ProvenancePropertyKeys]] properties and the document ids its recorded provenance lists, as graph
   * extraction at RAG ingest writes them (#2980).
   */
  private def nodeProvenance(node: Node): Set[String] =
    (ProvenancePropertyKeys.flatMap(node.properties.get).collect { case ujson.Str(s) => s }.toSet ++
      org.llm4s.knowledgegraph.DocumentProvenance.sources(node)).map(_.toLowerCase(java.util.Locale.ROOT))

  def lexicalScore(query: String, text: String): Double = {
    val q = tokenize(query)
    val t = tokenize(text)
    if (q.isEmpty || t.isEmpty) 0.0
    else {
      val overlap = q.intersect(t).size.toDouble
      overlap / math.sqrt(q.size.toDouble * t.size.toDouble)
    }
  }

  /** Whole words of at least [[MinTokenLength]] characters, lower-cased, without stopwords. */
  private def tokenize(input: String): Set[String] =
    input
      .toLowerCase(java.util.Locale.ROOT)
      .split("[^\\p{L}\\p{N}]+")
      .filter(t => t.length >= MinTokenLength && !Stopwords.contains(t))
      .toSet

  private def buildAdjacency(graph: Graph): Map[String, Set[String]] = {
    val map = mutable.Map.empty[String, mutable.Set[String]]
    graph.nodes.keys.foreach(id => map.update(id, mutable.Set.empty[String]))
    graph.edges.foreach { edge =>
      map.getOrElseUpdate(edge.source, mutable.Set.empty).add(edge.target)
      map.getOrElseUpdate(edge.target, mutable.Set.empty).add(edge.source)
    }
    map.view.mapValues(_.toSet).toMap
  }

  private def buildCommunityAdjacency(
    graph: Graph,
    communities: Vector[GraphCommunity]
  ): Map[String, Set[String]] = {
    val nodeToCommunity = communities.flatMap(c => c.nodeIds.map(_ -> c.id)).toMap
    val base            = communities.map(_.id -> mutable.Set.empty[String]).toMap

    graph.edges.foreach { edge =>
      (nodeToCommunity.get(edge.source), nodeToCommunity.get(edge.target)) match {
        case (Some(left), Some(right)) if left != right =>
          base(left).add(right)
          base(right).add(left)
        case _ =>
      }
    }

    base.view.mapValues(_.toSet).toMap
  }

  private def labelPropagationPartition(
    nodeIds: Set[String],
    adjacency: Map[String, Set[String]],
    iterations: Int
  ): Map[String, String] = {
    if (nodeIds.isEmpty) return Map.empty

    val sortedNodes = nodeIds.toSeq.sorted
    val assignment  = mutable.Map(sortedNodes.map(n => n -> n): _*)

    var iter = 0
    while (iter < iterations) {
      var changed = false
      sortedNodes.foreach { node =>
        val neighborCommunities = adjacency
          .getOrElse(node, Set.empty)
          .toSeq
          .flatMap(assignment.get)
          .groupBy(identity)
          .view
          .mapValues(_.size)
          .toMap

        if (neighborCommunities.nonEmpty) {
          val best = neighborCommunities.toSeq
            .sortBy { case (communityId, count) => (-count, communityId) }
            .head
            ._1
          if (best != assignment(node)) {
            assignment.update(node, best)
            changed = true
          }
        }
      }
      if (!changed) {
        iter = iterations
      } else {
        iter += 1
      }
    }

    // Canonicalize IDs for deterministic output.
    val canonical = assignment.toSeq
      .groupBy(_._2)
      .toSeq
      .sortBy(_._1)
      .zipWithIndex
      .map { case ((rawCommunityId, _), idx) => rawCommunityId -> s"C$idx" }
      .toMap

    assignment.toSeq.map { case (node, communityId) => node -> canonical(communityId) }.toMap
  }

  private def buildCommunitiesForLevel(
    graph: Graph,
    level: Int,
    assignment: Map[String, String],
    minCommunitySize: Int
  ): Vector[GraphCommunity] = {
    val grouped = assignment.groupBy(_._2).map { case (cid, entries) =>
      cid -> entries.keySet
    }

    val (large, small)     = grouped.partition { case (_, nodes) => nodes.size >= minCommunitySize }
    val mergedSmallNodeIds = small.values.flatten.toSet
    val merged =
      if (mergedSmallNodeIds.nonEmpty) large + (UnclusteredKey -> mergedSmallNodeIds)
      else large

    merged.toSeq
      .sortBy(_._1)
      .zipWithIndex
      .map { case ((key, nodeIds), idx) =>
        val edgeCount = graph.edges.count(e => nodeIds.contains(e.source) && nodeIds.contains(e.target))
        GraphCommunity(
          id = s"L$level-C$idx",
          level = level,
          nodeIds = nodeIds,
          edgeCount = edgeCount,
          // The lump is no community, so it is listed rather than summarised by the model as if it were coherent
          summary = if (key == UnclusteredKey) Some(unclusteredSummary(graph, nodeIds, minCommunitySize)) else None
        )
      }
      .toVector
  }

  private def unclusteredSummary(graph: Graph, nodeIds: Set[String], minCommunitySize: Int): String = {
    val listed = nodeIds.toSeq.sorted.flatMap(graph.nodes.get).take(MaxUnclusteredList).map(renderNode)
    val more   = nodeIds.size - listed.size
    val tail   = if (more > 0) s"; and $more more" else ""
    s"Unclustered nodes, not summarised: these ${nodeIds.size} nodes are in no community of at least " +
      s"$minCommunitySize nodes. ${listed.mkString("; ")}$tail"
  }

  private def summarizeCommunity(graph: Graph, community: GraphCommunity, llmClient: LLMClient): Result[String] = {
    val nodes = community.nodeIds.toSeq.sorted.flatMap(graph.nodes.get).take(25)
    if (nodes.isEmpty) {
      Left(ProcessingError("community_summary", s"Community ${community.id} has no nodes to summarize"))
    } else {
      val nodeLines = nodes.map(renderNode).mkString("\n")
      val edgeLines = graph.edges
        .filter(e => community.nodeIds.contains(e.source) && community.nodeIds.contains(e.target))
        .take(30)
        .map(e => s"${e.source} -[${e.relationship}]-> ${e.target}")
        .mkString("\n")

      val conversation = Conversation(
        Seq(
          SystemMessage("Summarize the graph community for retrieval. Focus on key themes and relationships."),
          UserMessage(
            PromptFence.render(
              s"Summarize community ${community.id} (hierarchy level ${community.level}) from the nodes and " +
                "relationships in the blocks below.",
              Seq("Nodes:" -> nodeLines, "Relationships:" -> edgeLines),
              closing = "Write a concise summary (3-6 sentences) describing themes and salient facts."
            )
          )
        )
      )

      llmClient.complete(conversation, SummaryModelTemp).map(_.content.trim)
    }
  }

  private def displayName(node: Node): String =
    NamePropertyKeys
      .flatMap(node.properties.get)
      .collectFirst { case ujson.Str(s) if s.trim.nonEmpty => s.trim }
      .getOrElse(node.id)

  /** A score as the prompt shows it: four decimals, with `.` and ASCII digits whatever the default locale is. */
  private def score(value: Double): String = "%.4f".formatLocal(java.util.Locale.ROOT, value)

  private def renderNode(node: Node): String =
    s"${node.id} [${node.label}] ${displayName(node)}"

  /** [[renderNode]] plus every other property as `key=value`, each value cut to [[MaxPropertyChars]]. */
  private def renderNodeDetailed(node: Node): String = {
    val name = displayName(node)
    // the recorded provenance is document ids, not a fact of the entity (#2980)
    val props = org.llm4s.knowledgegraph.DocumentProvenance
      .facts(node.properties)
      .toSeq
      .sortBy(_._1)
      .flatMap {
        case (k, ujson.Str(s)) => Option.when(s.trim != name)(s"$k=${truncate(s.trim, MaxPropertyChars)}")
        case (k, v)            => Some(s"$k=${truncate(v.render(), MaxPropertyChars)}")
      }
    if (props.isEmpty) renderNode(node) else s"${renderNode(node)}: ${props.mkString("; ")}"
  }

  private def renderEdge(e: Edge): String =
    s"${e.source} -[${e.relationship}]-> ${e.target}"

  /** Edges with both ends in `nodeIds`, nearest first when depths are known, at most [[MaxPromptEdges]]. */
  private def edgesAmong(
    graph: Graph,
    nodeIds: Set[String],
    depths: Map[String, Int]
  ): Seq[Edge] =
    graph.edges
      .filter(e => nodeIds.contains(e.source) && nodeIds.contains(e.target))
      .sortBy(e => math.max(depths.getOrElse(e.source, 0), depths.getOrElse(e.target, 0)))
      .take(MaxPromptEdges)

  /** `s` cut to `max` characters, marked with `...`, never between the halves of a surrogate pair (#3909). */
  private[graphrag] def truncate(s: String, max: Int): String =
    if (s.length <= max) s else CodePointBoundary.take(s, max) + "..."
}
