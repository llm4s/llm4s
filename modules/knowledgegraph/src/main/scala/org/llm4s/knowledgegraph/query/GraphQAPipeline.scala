package org.llm4s.knowledgegraph.query

import org.llm4s.context.tokens.{ Tokenizer, TokenizerId }
import org.llm4s.knowledgegraph.{ DocumentProvenance, Graph, Node, PromptFence, TextCut }
import org.llm4s.knowledgegraph.storage.{ Direction, GraphStore }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.{ CompletionOptions, Conversation, SystemMessage, UserMessage }
import org.llm4s.types.Result
import org.slf4j.LoggerFactory

/**
 * Graph-guided question answering pipeline.
 *
 * Uses graph structure to provide rich context for LLM answers. The pipeline follows
 * the pattern: identify entities -> traverse for context -> rank entities -> generate answer.
 *
 * Multi-hop traversal follows relationship chains to gather evidence beyond direct neighbors.
 * Citations name the nodes and edges the answer was given and the documents each came from (#2979).
 *
 * Context selection (#2975): a question's mentions are matched to nodes by name (exactly, or as whole words), the
 * model's guessed label only narrowing those matches; the best `maxEntities` become the identified entities, which
 * the translator is told about (#2973) and which one traversal of `maxHops` expands from. When the context is over
 * `maxContextNodes`, the identified entities are kept first and ranking (or result order) fills the rest; edges
 * touching them come first. Property values are cut at `maxPropertyChars`, paths at `maxPaths`, and the whole context
 * at `maxContextTokens` when set. An empty graph is answered without a model call.
 *
 * @example
 * {{{
 * val pipeline = new GraphQAPipeline(llmClient, graphStore)
 * val result: Result[GraphQAResult] = pipeline.ask("Who does Alice work with?")
 * result.foreach { r =>
 *   println(r.answer)
 *   r.citations.foreach(c => println(s"${c.nodeLabel} ${c.nodeId} from ${c.documents.mkString(", ")}"))
 * }
 * }}}
 *
 * @param llmClient The LLM client for entity identification and answer generation
 * @param graphStore The graph store containing the knowledge graph
 * @param config Pipeline configuration
 */
class GraphQAPipeline(
  llmClient: LLMClient,
  graphStore: GraphStore,
  config: GraphQAConfig = GraphQAConfig()
) {

  private val logger = LoggerFactory.getLogger(getClass)

  private val queryExecutor = new GraphQueryExecutor(
    graphStore,
    maxDepth = config.maxQueryDepth,
    maxCompositeSteps = config.maxCompositeSteps,
    maxPaths = config.maxPaths
  )
  private val queryTranslator = new GraphQueryTranslator(llmClient, graphStore)

  /**
   * Answers a natural language question using graph-guided context.
   *
   * Pipeline steps:
   * 1. Identify entities mentioned in the question
   * 2. Translate question to graph query, given those entities' ids
   * 3. Execute query to gather context subgraph, and traverse once from the entities
   * 4. Rank entities by importance (if enabled), keeping the identified ones
   * 5. Generate answer with graph context and citations
   *
   * @param question The natural language question
   * @return Right(result) with answer and citations, Left(error) on failure
   */
  def ask(question: String): Result[GraphQAResult] = answer(question, None)

  /**
   * Answers a question with an explicit pre-built graph query (skipping NL translation).
   *
   * Useful when the caller already knows the appropriate query structure.
   *
   * @param question The natural language question for the answer generation step
   * @param query The pre-built graph query to execute
   * @return Right(result) with answer and citations, Left(error) on failure
   */
  def askWithQuery(question: String, query: GraphQuery): Result[GraphQAResult] = answer(question, Some(query))

  private def answer(question: String, preset: Option[GraphQuery]): Result[GraphQAResult] =
    graphStore.stats().flatMap { stats =>
      if (stats.nodeCount == 0)
        Right(GraphQAResult(GraphQAPipeline.EmptyGraphAnswer, Seq.empty, Seq.empty, GraphQueryResult.empty))
      else
        for {
          entities    <- identifyEntities(question)
          graphQuery  <- preset.fold(queryTranslator.translate(question, entities))(Right(_))
          queryResult <- queryExecutor.execute(graphQuery)
          enriched    <- enrichWithTraversal(queryResult, entities, graphQuery)
          ranked           = applyRanking(enriched, entities)
          (context, shown) = selectContext(ranked)
          answer <- generateAnswer(question, context)
          // Only what the model was shown is cited, after any token budget (#2975)
          citations = if (config.includeCitations) buildCitations(shown) else Seq.empty
        } yield GraphQAResult(
          answer = answer,
          citations = citations,
          entities = entities,
          queryResult = ranked
        )
    }

  /**
   * Identifies entities mentioned in the question and matches them to graph nodes.
   */
  private[query] def identifyEntities(question: String): Result[Seq[IdentifiedEntity]] =
    for {
      schema <- queryTranslator.buildSchemaContext()
      conversation = Conversation(
        messages = List(
          SystemMessage(entityIdentificationSystemPrompt),
          // The schema comes from documents and the question from the user: both fenced (#2982)
          UserMessage(
            PromptFence.render(
              "Extract the entities the question in the block below mentions, using the graph schema.",
              Seq("Graph schema:" -> schema, "Question:" -> question),
              closing = "Extract entities:"
            )
          )
        )
      )
      completion <- llmClient.complete(conversation, CompletionOptions(temperature = Some(0.0)))
      entities   <- resolveEntitiesToNodes(parseEntityResponse(completion.content))
    } yield entities

  /**
   * Traverses `maxHops` (clamped to `maxQueryDepth`; 0 adds only the entities) from the identified entities the query
   * did not already explore that far, all at once (#2975). A `FindNeighbors` from an entity covers it to the query's
   * depth; any other appearance in the result covers it to depth 0, so an entity the query only found still gets
   * its neighbourhood.
   */
  private def enrichWithTraversal(
    queryResult: GraphQueryResult,
    entities: Seq[IdentifiedEntity],
    query: GraphQuery
  ): Result[GraphQueryResult] = {
    val depth = math.max(0, math.min(config.maxHops, config.maxQueryDepth))
    def covered(q: GraphQuery): Map[String, Int] = q match {
      case GraphQuery.FindNeighbors(id, Direction.Both, None, d) =>
        Map(id -> math.max(1, math.min(d, config.maxQueryDepth)))
      case c: GraphQuery.CompositeQuery =>
        // Only the steps the executor runs explore anything
        queryExecutor.stepsRun(c).map(covered).foldLeft(Map.empty[String, Int]) { (acc, m) =>
          m.foldLeft(acc) { case (a, (id, d)) => a.updated(id, math.max(d, a.getOrElse(id, 0))) }
        }
      case _ => Map.empty
    }
    val coverage = covered(query)
    val present  = queryResult.nodes.map(_.id).toSet
    val pending = entities.map(_.nodeId).distinct.filter { id =>
      val reached = coverage.get(id).orElse(if (present.contains(id)) Some(0) else None)
      reached.forall(_ < depth)
    }
    if (pending.isEmpty) Right(queryResult)
    else
      queryExecutor.neighborhood(pending, depth, Direction.Both, None).map { case (nodes, edges, _) =>
        queryResult.merge(GraphQueryResult(nodes, edges))
      }
  }

  /**
   * Trims the result to `maxContextNodes` nodes, `maxContextEdges` edges and `maxPaths` paths, ranking or not. The
   * identified entities are kept first, so a hub the question names keeps its edges (#2975).
   */
  private def applyRanking(queryResult: GraphQueryResult, entities: Seq[IdentifiedEntity]): GraphQueryResult = {
    val resultIds = queryResult.nodes.map(_.id).toSet
    val pinned    = entities.map(_.nodeId).distinct.filter(resultIds.contains).take(config.maxContextNodes)
    val others    = queryResult.nodes.map(_.id).filterNot(pinned.toSet.contains)
    // Pinned first in every case, so a token budget (which keeps a prefix) never cuts an identified entity
    val keptIds: Seq[String] =
      if (queryResult.nodes.size <= config.maxContextNodes) pinned ++ others
      else {
        val ordered =
          if (!config.useRanking) others
          else {
            val subgraph = Graph(queryResult.nodes.map(n => n.id -> n).toMap, queryResult.edges.toList)
            val scores: Map[String, Double] = config.rankingAlgorithm match {
              case RankingAlgorithm.PageRank              => GraphRanking.pageRank(subgraph)
              case RankingAlgorithm.BetweennessCentrality => GraphRanking.betweennessCentrality(subgraph)
              case RankingAlgorithm.ClosenessCentrality   => GraphRanking.closenessCentrality(subgraph)
              case RankingAlgorithm.DegreeCentrality      => GraphRanking.degreeCentrality(subgraph)
            }
            others.sortBy(id => (-scores.getOrElse(id, 0.0), id))
          }
        pinned ++ ordered.take(config.maxContextNodes - pinned.size)
      }
    val kept             = keptIds.toSet
    val pinnedSet        = pinned.toSet
    val byId             = queryResult.nodes.map(n => n.id -> n).toMap
    val nodes            = keptIds.flatMap(byId.get)
    val candidates       = queryResult.edges.filter(e => kept.contains(e.source) && kept.contains(e.target))
    val (touching, rest) = candidates.partition(e => pinnedSet.contains(e.source) || pinnedSet.contains(e.target))
    queryResult.copy(
      nodes = nodes,
      edges = (touching ++ rest).take(config.maxContextEdges),
      paths = queryResult.paths.take(config.maxPaths)
    )
  }

  private def renderValue(v: ujson.Value): String = {
    val text = v match {
      case ujson.Str(s) => s
      case other        => other.toString
    }
    if (text.length <= config.maxPropertyChars) text
    else {
      val kept = TextCut.prefix(text, config.maxPropertyChars)
      kept + s"... [${text.length - kept.length} more chars]"
    }
  }

  /**
   * Builds a human-readable context string from the query result for the LLM.
   */
  private[query] def buildContext(queryResult: GraphQueryResult): String = selectContext(queryResult)._1

  /** The context string and the nodes, edges and paths it shows, after the token budget. */
  private def selectContext(queryResult: GraphQueryResult): (String, GraphQueryResult) = {
    val nodeLines = queryResult.nodes.map { node =>
      // Provenance is not a fact about the entity: it is cited, not shown (#2979)
      val propsStr = DocumentProvenance
        .facts(node.properties)
        .toSeq
        .sortBy(_._1)
        .map { case (k, v) => s"$k: ${renderValue(v)}" }
        .mkString(", ")
      s"- [${node.label}] ${node.id}: $propsStr"
    }

    val edgeLines = queryResult.edges.map(edge => s"- ${edge.source} -[${edge.relationship}]-> ${edge.target}")

    val shownPaths = queryResult.paths.take(config.maxPaths)
    val pathLines = shownPaths.zipWithIndex.map { case (path, idx) =>
      val steps = path.map(e => s"${e.source} -[${e.relationship}]-> ${e.target}").mkString(" -> ")
      s"Path ${idx + 1}: $steps"
    }

    val (nodesIn, edgesIn, pathsIn) =
      config.maxContextTokens.flatMap(b => GraphQAPipeline.tokenizer.map(b -> _)) match {
        case None                      => (nodeLines, edgeLines, pathLines)
        case Some((budget, tokenizer)) =>
          // Nodes first, then edges, then paths, each line whole, until the budget is spent
          var left = budget - tokenizer.count("Entities:\n\nRelationships:\n")
          def fit(lines: Seq[String]): Seq[String] = lines.takeWhile { line =>
            val cost = tokenizer.count(line) + 1
            if (cost <= left) { left -= cost; true }
            else { left = 0; false }
          }
          val n = fit(nodeLines)
          val e = fit(edgeLines)
          val p = fit(pathLines)
          (n, e, p)
      }

    val pathsSection = if (pathsIn.nonEmpty) s"\nPaths:\n${pathsIn.mkString("\n")}" else ""

    val context =
      s"""Entities:
         |${nodesIn.mkString("\n")}
         |
         |Relationships:
         |${edgesIn.mkString("\n")}
         |$pathsSection""".stripMargin
    // fit keeps a prefix of each list, so the shown elements are the same-length prefixes
    val shown = queryResult.copy(
      nodes = queryResult.nodes.take(nodesIn.size),
      edges = queryResult.edges.take(edgesIn.size),
      paths = shownPaths.take(pathsIn.size)
    )
    (context, shown)
  }

  /**
   * Generates the final answer using the LLM with graph context.
   */
  private def generateAnswer(question: String, context: String): Result[String] = {
    val conversation = Conversation(
      messages = List(
        SystemMessage(answerGenerationSystemPrompt),
        // The context is document text and the question is the user's: both fenced (#2982)
        UserMessage(
          PromptFence.render(
            "Answer the question in the block below from the knowledge graph context in the block before it.",
            Seq("Knowledge Graph Context:" -> context, "Question:" -> question),
            closing = "Answer the question based on the knowledge graph context above. Be specific and cite " +
              "the entities and relationships that support your answer."
          )
        )
      )
    )

    llmClient
      .complete(conversation, CompletionOptions(temperature = Some(config.temperature)))
      .map(_.content)
  }

  /**
   * Cites what the model was shown (#2979): each node, then each edge, then each edge of a shown path not already
   * cited, with the documents it came from; at most `maxNodeCitations` nodes and `maxEdgeCitations` edges.
   */
  private def buildCitations(queryResult: GraphQueryResult): Seq[Citation] = {
    def docs(properties: Map[String, ujson.Value]) = DocumentProvenance.sources(properties).toSeq.sorted
    val nodeCitations = queryResult.nodes
      .take(math.max(0, config.maxNodeCitations))
      .map(node => Citation(nodeId = node.id, nodeLabel = node.label, documents = docs(node.properties)))
    val labels = queryResult.nodes.map(n => n.id -> n.label).toMap
    val edges  = (queryResult.edges ++ queryResult.paths.flatten).distinctBy(_.key)
    val edgeCitations = edges.take(math.max(0, config.maxEdgeCitations)).map { edge =>
      Citation(
        nodeId = edge.source,
        nodeLabel = labels.getOrElse(edge.source, "Unknown"),
        relationship = Some(edge.relationship),
        targetId = Some(edge.target),
        documents = docs(edge.properties)
      )
    }
    nodeCitations ++ edgeCitations
  }

  // --- Entity identification ---

  private val entityIdentificationSystemPrompt: String =
    """You are an entity extraction expert. Given a question, identify the key entities
      |that should be looked up in a knowledge graph.
      |
      |Output ONLY a valid JSON array of entity mentions. Each mention is an object with:
      |- "mention": the entity text as it appears in the question
      |- "label": the likely entity type (e.g., "Person", "Organization", "Location", "Concept")
      |
      |Example: [{"mention": "Alice", "label": "Person"}, {"mention": "Acme Corp", "label": "Organization"}]
      |
      |Output ONLY the JSON array, nothing else.""".stripMargin

  /** The reply's mentions; an unreadable reply is no mentions, with a warning (#2975). */
  private def parseEntityResponse(reply: String): Seq[(String, Option[String])] =
    ModelJson.first(reply, '[', "entity identification") match {
      case Left(e) =>
        logger.warn(s"Could not read the entity identification reply, so no entities are used: ${e.message}")
        Seq.empty
      case Right(json) =>
        json.arr.toSeq.flatMap { item =>
          ModelJson.optString(item, "mention", "entity").toOption.flatten.map { mention =>
            mention -> ModelJson.optString(item, "label", "entity").toOption.flatten
          }
        }
    }

  /**
   * Resolves mentions to nodes by name: an exact match on a node's `name` (or `title`) is confidence 1.0, an exact
   * match on another string property 0.8, and the mention as whole words of the name 0.7; a blank mention matches
   * nothing. The guessed label only narrows the matches, when some of them have it. Each node is kept once, at its
   * best confidence, and the best `maxEntities` are returned (#2975).
   */
  private def resolveEntitiesToNodes(mentions: Seq[(String, Option[String])]): Result[Seq[IdentifiedEntity]] = {
    val normalized = mentions.flatMap { case (mention, label) =>
      val m = GraphQAPipeline.normalize(mention)
      if (m.isEmpty) None else Some((mention, m, label))
    }
    // Per mention, every node it matches, at its confidence; read a page of nodes at a time, so the whole graph is
    // never held at once (#2976)
    // A loop, not recursion through flatMap: a graph may have any number of pages
    @scala.annotation.tailrec
    def scan(after: Option[String], acc: Vector[Vector[(Node, Double)]]): Result[Vector[Vector[(Node, Double)]]] =
      graphStore.loadPage(GraphQAPipeline.EntityScanPageSize, after) match {
        case Left(e) => Left(e)
        case Right(page) =>
          val nodes = page.graph.nodes.values.toVector.sortBy(_.id)
          val next = acc.zip(normalized).map { case (found, (_, m, _)) =>
            found ++ nodes.flatMap(n => GraphQAPipeline.matchScore(n, m).map(n -> _))
          }
          page.next match {
            case None    => Right(next)
            case Some(c) => scan(Some(c), next)
          }
      }
    if (normalized.isEmpty) Right(Seq.empty)
    else
      scan(None, Vector.fill(normalized.size)(Vector.empty)).map { scoredPerMention =>
        scoredPerMention
          .zip(normalized)
          .flatMap { case (scored, (mention, _, label)) =>
            val labelled = label.toSeq.flatMap(l => scored.filter(_._1.label.equalsIgnoreCase(l)))
            (if (labelled.nonEmpty) labelled else scored).map { case (n, confidence) =>
              IdentifiedEntity(mention = mention, nodeId = n.id, nodeLabel = n.label, confidence = confidence)
            }
          }
          .groupBy(_.nodeId)
          .values
          .map(_.maxBy(_.confidence))
          .toSeq
          .sortBy(e => (-e.confidence, e.nodeId))
          .take(math.max(0, config.maxEntities))
      }
  }

  // --- System prompts ---

  private val answerGenerationSystemPrompt: String =
    """You are a knowledgeable assistant that answers questions based on knowledge graph data.
      |
      |You will be given:
      |1. A knowledge graph context containing entities (nodes) and their relationships (edges)
      |2. A question to answer
      |
      |Guidelines:
      |- Answer ONLY based on the information provided in the knowledge graph context
      |- Be specific and reference the entities and relationships that support your answer
      |- If the context doesn't contain enough information, say so clearly
      |- For multi-hop questions, trace the reasoning path through the relationships
      |- Keep your answer concise but complete""".stripMargin
}

private[query] object GraphQAPipeline {

  /** The answer to any question on an empty graph, given without a model call. */
  val EmptyGraphAnswer: String = "The knowledge graph is empty, so it holds nothing to answer from."

  lazy val tokenizer: Option[org.llm4s.context.tokens.StringTokenizer] =
    Tokenizer.lookupStringTokenizer(TokenizerId.CL100K_BASE)

  /** The nodes read per page while resolving mentions to nodes. */
  val EntityScanPageSize: Int = 1000

  def normalize(s: String): String = s.trim.toLowerCase.replaceAll("\\s+", " ")

  private val NameKeys = Set("name", "title")

  private def wholeWords(text: String, phrase: String): Boolean =
    s"(^|[^\\p{L}\\p{N}])${java.util.regex.Pattern.quote(phrase)}([^\\p{L}\\p{N}]|$$)".r.findFirstIn(text).isDefined

  def matchScore(node: Node, mention: String): Option[Double] = {
    val strings = node.properties.toSeq.collect { case (k, ujson.Str(v)) => k.toLowerCase -> normalize(v) }
    val names   = strings.collect { case (k, v) if NameKeys.contains(k) => v }
    if (names.contains(mention)) Some(1.0)
    else if (strings.exists(_._2 == mention)) Some(0.8)
    else if (names.exists(n => wholeWords(n, mention))) Some(0.7)
    else None
  }
}
