package org.llm4s.knowledgegraph.query

/**
 * Configuration for the graph-guided question answering pipeline.
 *
 * @example
 * {{{
 * val config = GraphQAConfig(
 *   maxHops = 3,
 *   useRanking = true,
 *   rankingAlgorithm = RankingAlgorithm.PageRank,
 *   includeCitations = true
 * )
 * val pipeline = new GraphQAPipeline(llmClient, graphStore, config)
 * }}}
 *
 * @param maxHops Maximum number of hops for graph traversal during context gathering
 * @param maxContextNodes Maximum number of nodes to include in LLM context
 * @param maxContextEdges Maximum number of edges to include in LLM context, whether or not ranking is used
 * @param useRanking Whether to use graph ranking algorithms to prioritize entities
 * @param rankingAlgorithm Which ranking algorithm to use (when useRanking is true)
 * @param includeCitations Whether to track and return source citations
 * @param temperature LLM temperature for answer generation (lower = more deterministic)
 * @param maxQueryDepth The ceiling on any depth or hop count, from the model's query, `maxHops` or a tool call (#2974)
 * @param maxCompositeSteps The most steps a model's composite query runs
 * @param maxPaths The most paths a path query returns, and the most the context shows
 * @param maxEntities The most entities identified from a question, the best matches first (#2975)
 * @param maxPropertyChars The longest property value the context shows; a longer one is cut and marked
 * @param maxContextTokens An optional budget for the whole context, counted with the `cl100k_base` tokenizer; lines
 *                         past it are left out
 * @param maxNodeCitations The most nodes cited, in the order the context shows them (#2979)
 * @param maxEdgeCitations The most edges cited, in the order the context shows them, then those of its paths (#2979)
 *
 * Build one with `GraphQAConfig(...)` and named arguments, and change it with the `with*` setters; the constructor and
 * `copy` are private, so a new field never breaks callers (#2982).
 */
final case class GraphQAConfig private (
  maxHops: Int,
  maxContextNodes: Int,
  maxContextEdges: Int,
  useRanking: Boolean,
  rankingAlgorithm: RankingAlgorithm,
  includeCitations: Boolean,
  temperature: Double,
  maxQueryDepth: Int,
  maxCompositeSteps: Int,
  maxPaths: Int,
  maxEntities: Int,
  maxPropertyChars: Int,
  maxContextTokens: Option[Int],
  maxNodeCitations: Int,
  maxEdgeCitations: Int
) {

  def withMaxHops(maxHops: Int): GraphQAConfig = copy(maxHops = maxHops)

  def withMaxContextNodes(maxContextNodes: Int): GraphQAConfig = copy(maxContextNodes = maxContextNodes)

  def withMaxContextEdges(maxContextEdges: Int): GraphQAConfig = copy(maxContextEdges = maxContextEdges)

  def withUseRanking(useRanking: Boolean): GraphQAConfig = copy(useRanking = useRanking)

  def withRankingAlgorithm(rankingAlgorithm: RankingAlgorithm): GraphQAConfig =
    copy(rankingAlgorithm = rankingAlgorithm)

  def withIncludeCitations(includeCitations: Boolean): GraphQAConfig = copy(includeCitations = includeCitations)

  def withTemperature(temperature: Double): GraphQAConfig = copy(temperature = temperature)

  def withMaxQueryDepth(maxQueryDepth: Int): GraphQAConfig = copy(maxQueryDepth = maxQueryDepth)

  def withMaxCompositeSteps(maxCompositeSteps: Int): GraphQAConfig = copy(maxCompositeSteps = maxCompositeSteps)

  def withMaxPaths(maxPaths: Int): GraphQAConfig = copy(maxPaths = maxPaths)

  def withMaxEntities(maxEntities: Int): GraphQAConfig = copy(maxEntities = maxEntities)

  def withMaxPropertyChars(maxPropertyChars: Int): GraphQAConfig = copy(maxPropertyChars = maxPropertyChars)

  def withMaxContextTokens(maxContextTokens: Int): GraphQAConfig = copy(maxContextTokens = Some(maxContextTokens))

  def withMaxContextTokens(maxContextTokens: Option[Int]): GraphQAConfig = copy(maxContextTokens = maxContextTokens)

  def withMaxNodeCitations(maxNodeCitations: Int): GraphQAConfig = copy(maxNodeCitations = maxNodeCitations)

  def withMaxEdgeCitations(maxEdgeCitations: Int): GraphQAConfig = copy(maxEdgeCitations = maxEdgeCitations)
}

object GraphQAConfig {

  /** Creates a [[GraphQAConfig]]. Named arguments are the supported way to construct one. */
  def apply(
    maxHops: Int = 3,
    maxContextNodes: Int = 50,
    maxContextEdges: Int = 100,
    useRanking: Boolean = true,
    rankingAlgorithm: RankingAlgorithm = RankingAlgorithm.PageRank,
    includeCitations: Boolean = true,
    temperature: Double = 0.2,
    maxQueryDepth: Int = GraphQueryExecutor.DefaultMaxDepth,
    maxCompositeSteps: Int = GraphQueryExecutor.DefaultMaxCompositeSteps,
    maxPaths: Int = GraphQueryExecutor.DefaultMaxPaths,
    maxEntities: Int = 10,
    maxPropertyChars: Int = 500,
    maxContextTokens: Option[Int] = None,
    maxNodeCitations: Int = 20,
    maxEdgeCitations: Int = 20
  ): GraphQAConfig =
    new GraphQAConfig(
      maxHops,
      maxContextNodes,
      maxContextEdges,
      useRanking,
      rankingAlgorithm,
      includeCitations,
      temperature,
      maxQueryDepth,
      maxCompositeSteps,
      maxPaths,
      maxEntities,
      maxPropertyChars,
      maxContextTokens,
      maxNodeCitations,
      maxEdgeCitations
    )
}

/**
 * Available graph ranking algorithms for entity prioritization.
 */
sealed trait RankingAlgorithm

object RankingAlgorithm {
  case object PageRank              extends RankingAlgorithm
  case object BetweennessCentrality extends RankingAlgorithm
  case object ClosenessCentrality   extends RankingAlgorithm
  case object DegreeCentrality      extends RankingAlgorithm
}

/**
 * Result of graph-guided question answering.
 *
 * @param answer The generated answer text
 * @param citations Sources that contributed to the answer
 * @param entities Key entities identified in the question and used for context
 * @param queryResult The raw graph query result used for context
 */
case class GraphQAResult(
  answer: String,
  citations: Seq[Citation],
  entities: Seq[IdentifiedEntity],
  queryResult: GraphQueryResult
) {

  /** The ids of the documents the citations name, sorted: the sources of what the answer was given (#2979). */
  def sourceDocuments: Seq[String] = citations.flatMap(_.documents).distinct.sorted
}

/**
 * A node or edge the answer was given, and the documents it came from (#2979).
 *
 * A node citation names the node; an edge citation names its source node, its `relationship` and its `targetId`.
 * `documents` are the ids of the `DocumentSource`s that contributed the element, as
 * [[org.llm4s.knowledgegraph.DocumentProvenance]] records them; empty when the element records none, as for a graph
 * written without `MultiDocumentGraphBuilder`'s store or `SourceTrackedGraph.stamped`.
 *
 * @param nodeId The cited node, or the edge's source node
 * @param nodeLabel The label of that node
 * @param relationship The edge's relationship type; `None` for a node
 * @param targetId The edge's target node; `None` for a node
 * @param documents The ids of the documents that contributed the element, sorted
 */
final case class Citation(
  nodeId: String,
  nodeLabel: String,
  relationship: Option[String] = None,
  targetId: Option[String] = None,
  documents: Seq[String] = Seq.empty
) {

  /** Whether this cites an edge rather than a node. */
  def isEdge: Boolean = relationship.isDefined
}

/**
 * An entity identified from the user's question and matched to a graph node.
 *
 * @param mention The text mention from the question
 * @param nodeId The matched node ID in the graph
 * @param nodeLabel The label of the matched node
 * @param confidence Matching confidence score (0.0 to 1.0): 1.0 for an exact name match, less for a whole-word one;
 *                   entities are ranked by it
 */
case class IdentifiedEntity(
  mention: String,
  nodeId: String,
  nodeLabel: String,
  confidence: Double = 1.0
)
