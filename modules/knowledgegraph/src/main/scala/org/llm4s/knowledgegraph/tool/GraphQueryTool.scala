package org.llm4s.knowledgegraph.tool

import org.llm4s.error.ValidationError
import org.llm4s.knowledgegraph.query.{ GraphQAConfig, GraphQAPipeline, GraphQAResult }
import org.llm4s.knowledgegraph.storage.GraphStore
import org.llm4s.llmconnect.LLMClient
import org.llm4s.toolapi._
import org.llm4s.types.Result
import org.llm4s.util.CodePointBoundary
import upickle.default._

/**
 * Result returned by the graph query tool to the agent.
 *
 * @param answer The generated answer
 * @param citations The nodes and edges the answer was given, each as `[Label] id` or `[Label] source -[REL]-> target`,
 *                  followed by ` (documents: ...)` when the element records its source documents (#2979)
 * @param entityCount Number of entities used for context
 */
case class GraphQueryToolResult(
  answer: String,
  citations: Seq[String],
  entityCount: Int
)

object GraphQueryToolResult {
  implicit val graphQueryToolResultRW: ReadWriter[GraphQueryToolResult] = macroRW[GraphQueryToolResult]
}

/**
 * Agent tool integration for graph-guided question answering.
 *
 * Wraps [[org.llm4s.knowledgegraph.query.GraphQAPipeline GraphQAPipeline]] as a [[org.llm4s.toolapi.ToolFunction ToolFunction]] that an Agent can call to query
 * a knowledge graph using natural language. The tool accepts a question and optional
 * configuration, executes the full QA pipeline, and returns the answer with citations.
 *
 * The tool's result goes back to the agent's model, so it is bounded: at most `maxCitations` citations, each cut to
 * `maxCitationChars` characters, and an answer cut to `maxAnswerChars` (#2982).
 *
 * @example
 * {{{
 * import org.llm4s.agent.Agent
 * import org.llm4s.knowledgegraph.tool.GraphQueryTool
 * import org.llm4s.toolapi.ToolRegistry
 *
 * for {
 *   tool   <- GraphQueryTool.toolSafe(llmClient, graphStore)
 *   tools  <- ToolRegistry.of(Seq(tool))
 *   agent  <- Agent.builder("assistant", llmClient).withTools(tools).build()
 *   result <- agent.run("Who does Alice work with?")
 * } yield result.answer
 * }}}
 */
object GraphQueryTool {

  private def schema(config: GraphQAConfig) = Schema
    .`object`[Map[String, Any]]("Graph query parameters")
    .withProperty(
      Schema.property(
        "question",
        Schema.string("The natural language question to ask about the knowledge graph")
      )
    )
    .withProperty(
      Schema.property(
        "max_hops",
        Schema.integer(s"Maximum number of relationship hops for traversal (default: ${config.maxHops})"),
        required = false
      )
    )

  /**
   * Creates the graph query tool instance, returning a Result for safe error handling.
   *
   * @param llmClient The LLM client for the QA pipeline
   * @param graphStore The graph store containing the knowledge graph
   * @param config Optional QA pipeline configuration
   * @param maxCitations The most citations the result carries, in the pipeline's order
   * @param maxCitationChars The longest citation; a longer one, such as a long property value, is cut and marked
   * @param maxAnswerChars The longest answer; a longer one is cut and marked
   * @return Right(tool) on success, Left(error) on failure, including a limit below 1
   */
  def toolSafe(
    llmClient: LLMClient,
    graphStore: GraphStore,
    config: GraphQAConfig = GraphQAConfig(),
    maxCitations: Int = DefaultMaxCitations,
    maxCitationChars: Int = DefaultMaxCitationChars,
    maxAnswerChars: Int = DefaultMaxAnswerChars
  ): Result[ToolFunction[GraphQueryToolResult]] =
    for {
      _ <- positive("maxCitations", maxCitations)
      _ <- positive("maxCitationChars", maxCitationChars)
      _ <- positive("maxAnswerChars", maxAnswerChars)
      limits = Limits(maxCitations, maxCitationChars, maxAnswerChars)
      tool <- build(llmClient, graphStore, config, limits)
    } yield tool

  /** The default of `toolSafe`'s `maxCitations`. */
  val DefaultMaxCitations: Int = 20

  /** The default of `toolSafe`'s `maxCitationChars`. */
  val DefaultMaxCitationChars: Int = 300

  /** The default of `toolSafe`'s `maxAnswerChars`. */
  val DefaultMaxAnswerChars: Int = 8000

  final private case class Limits(citations: Int, citationChars: Int, answerChars: Int)

  private def positive(field: String, value: Int): Result[Unit] =
    if (value >= 1) Right(()) else Left(ValidationError(field, s"must be at least 1, was $value"))

  private def build(
    llmClient: LLMClient,
    graphStore: GraphStore,
    config: GraphQAConfig,
    limits: Limits
  ): Result[ToolFunction[GraphQueryToolResult]] =
    ToolBuilder[GraphQueryToolResult](
      name = "graph_query",
      description = "Query a knowledge graph using natural language. " +
        "Finds entities, traverses relationships, and generates answers with citations. " +
        "Use this tool when you need to find information about entities and their relationships " +
        "in the knowledge graph.",
      schema = schema(config)
    ).withHandler { extractor =>
      for {
        question <- extractor.getString("question")
        maxHops  <- extractor.getOptionalInt("max_hops")
        pipeline = new GraphQAPipeline(
          llmClient,
          graphStore,
          // A tool call's hop count is clamped to 0..maxQueryDepth (#2974)
          maxHops.map(h => config.withMaxHops(math.max(0, math.min(h, config.maxQueryDepth)))).getOrElse(config)
        )
        result <- pipeline.ask(question).left.map(e => ToolHandlerError.failed(e.formatted))
      } yield toToolResult(result, limits)
    }.build()

  /**
   * Converts a GraphQAResult into the tool result format, within `limits`: citation strings carry ids and document
   * ids, which can be long.
   */
  private def toToolResult(result: GraphQAResult, limits: Limits): GraphQueryToolResult =
    GraphQueryToolResult(
      answer = cut(result.answer, limits.answerChars),
      citations = result.citations.take(limits.citations).map { c =>
        val edge = c.relationship.fold("")(r => s" -[$r]-> ${c.targetId.getOrElse("?")}")
        val docs = if (c.documents.isEmpty) "" else s" (documents: ${c.documents.mkString(", ")})"
        cut(s"[${c.nodeLabel}] ${c.nodeId}$edge$docs", limits.citationChars)
      },
      entityCount = result.entities.size
    )

  private def cut(s: String, max: Int): String =
    if (s.length <= max) s
    else {
      val kept = CodePointBoundary.take(s, max)
      kept + s"... [${s.length - kept.length} more chars]"
    }
}
