package fix.v10

import org.llm4s.agent.Suspension
import org.llm4s.agent.graph.{ ClaimRequest, Commit, FencingToken, RunId, RunResumedDetails }
import org.llm4s.agent.memory.{ ConsolidationConfig, MemoryBounds, PostgresMemoryStore }
import org.llm4s.chunking.ChunkMetadata
import org.llm4s.llmconnect.config.OpenAIConfig
import org.llm4s.model.ModelMetadata
import org.llm4s.rag.{ RAGAnswerResult, RAGConfig }
import org.llm4s.rag.loader.DirectoryLoader
import org.llm4s.rag.evaluation.EvalSummary
import org.llm4s.security.Secret
import org.llm4s.toolapi.builtin.core.DateTimeResult
import org.llm4s.toolapi.builtin.filesystem.{ FileConfig, ReadFileResult, WriteConfig }
import org.llm4s.toolapi.builtin.http.HTTPResult
import org.llm4s.trace.TraceEvent
import org.llm4s.types.ProviderModelTypes.ModelName

// OpenAIConfig gained `api`, `reasoningSummary` and `keepReasoning`, ModelMetadata `supportedEndpoints`: a positional
// pattern with 1.0.0's eleven or eight patterns gets a `_` for each, and the field it binds keeps its position.
object PositionalPatternsGainFieldsTest {
  def modelOf(config: OpenAIConfig): ModelName = config match {
    case OpenAIConfig(_, model, _, _, _, _, _, _, _, _, _, _, _, _) => model
  }

  def mode(metadata: ModelMetadata): String = metadata match {
    case ModelMetadata(id, _, mode, _, _, _, _, _, _) => s"$id $mode"
  }

  // MemoryBounds gained `owner`, PostgresMemoryStore.Config `tenant` and `embeddingDimensions` (#3032, #3034, #3037)
  def maxOf(bounds: MemoryBounds): Int = bounds match {
    case MemoryBounds(max, _, _) => max
  }

  def tableOf(config: PostgresMemoryStore.Config): String = config match {
    case PostgresMemoryStore.Config(_, _, _, _, _, table, _, _, _) => table
  }

  // ConsolidationConfig gained `maxMemoriesScanned` (#3040)
  def groupOf(config: ConsolidationConfig): Int = config match {
    case ConsolidationConfig(max, _, _) => max
  }

  // RAGConfig gained `legFailurePolicy` (#2995), `embeddingBatching` (#3001), `answerContext` (#3024), `vectorStore`
  // and `keywordIndex` (#3023)
  def topK(config: RAGConfig): Int = config match {
    case RAGConfig(_, _, _, _, _, _, topK, _, _, _, _, _, _, _, _, _, _, _, _, _, _, _, _, _, _, _, _, _, _, _, _, _, _) => topK
  }

  // DirectoryLoader gained `includeHidden`, `excludedDirectories` and `relativeIdPrefix` (#3027)
  def rootOf(loader: DirectoryLoader): java.nio.file.Path = loader match {
    case DirectoryLoader(path, _, _, _, _, _, _, _, _) => path
  }

  // RAGAnswerResult gained `citations`, `droppedForBudget` and `droppedAsDuplicates` (#3024)
  def answerOf(result: RAGAnswerResult): String = result match {
    case RAGAnswerResult(answer, _, _, _, _, _, _, _) => answer
  }

  // ChunkMetadata gained `sectionHeadings` (#3010)
  def offsetOf(metadata: ChunkMetadata): (Option[Int], Seq[String]) = metadata match {
    case ChunkMetadata(_, start, _, headings, _, _, _) => (start, headings)
  }

  // EvalSummary gained `failures` (#3017)
  def scoreOf(summary: EvalSummary): Double = summary match {
    case EvalSummary(_, _, score, _, _) => score
  }

  // FileConfig gained `blockedNames` and `allowHardLinks`, WriteConfig `allowHardLinks` (#3272)
  def allowedOf(config: FileConfig): Option[Seq[String]] = config match {
    case FileConfig(_, allowed, _, _, _, _) => allowed
  }

  def writableOf(config: WriteConfig): Seq[String] = config match {
    case WriteConfig(paths, _, _, _, _, _, _) => paths
  }

  // DateTimeResult gained `rfc3339` and `epochSeconds` (#3065)
  def zoneOf(result: DateTimeResult): String = result match {
    case DateTimeResult(_, zone, _, _, _, _, _) => zone
  }

  // HTTPResult gained `binary` (#3057)
  def statusOf(result: HTTPResult): Int = result match {
    case HTTPResult(_, _, status, _, _, _, _, _, _, _, _) => status
  }

  // ReadFileResult gained `nextOffset` (#3273)
  def contentOf(result: ReadFileResult): String = result match {
    case ReadFileResult(_, content, _, _, _, _) => content
  }

  // Commit gained `id` (#3262)
  def tokenOf(commit: Commit): FencingToken = commit match {
    case Commit(token, _, _, _, _, _, _, _, _) => token
  }

  // ClaimRequest gained `id` (#3338)
  def holderOf(request: ClaimRequest): RunId = request match {
    case ClaimRequest(holder, _, _, _) => holder
  }

  // RunOrigin gained `background` (#2452)
  def parentOf(origin: org.llm4s.agent.graph.RunOrigin): org.llm4s.agent.graph.ThreadId = origin match {
    case org.llm4s.agent.graph.RunOrigin(parent, _, _, _, _, _, _) => parent
  }

  // RunResumedDetails gained `skipped` and `edited` (#1749)
  def answeredOf(details: RunResumedDetails): Vector[String] = details match {
    case RunResumedDetails(answered, _, _, _, _) => answered
  }

  // Suspension gained `taskCalls` (#2451)
  def approvalCount(suspension: Suspension): Int = suspension match {
    case Suspension(approvals, _, _, _, _, _) => approvals.size
  }

  // AnthropicConfig gained `headers` (#3133)
  def gained1(value: org.llm4s.llmconnect.config.AnthropicConfig): Any = value match {
    case org.llm4s.llmconnect.config.AnthropicConfig(_, first, _, _, _, _, _, _, _, _, _) => first
  }

  // VertexAIConfig gained `baseUrl` (#3134)
  def gained2(value: org.llm4s.llmconnect.config.VertexAIConfig): Any = value match {
    case org.llm4s.llmconnect.config.VertexAIConfig(first, _, _, _, _, _, _, _, _, _, _) => first
  }

  // StringSchema gained `pattern` (#2954)
  def gained3(value: org.llm4s.toolapi.StringSchema): Any = value match {
    case org.llm4s.toolapi.StringSchema(first, _, _, _, _) => first
  }

  // SweepPolicy gained `threadAge` (#3260)
  def gained4(value: org.llm4s.agent.graph.SweepPolicy): Any = value match {
    case org.llm4s.agent.graph.SweepPolicy(first, _, _, _) => first
  }

  // ThreadQuery gained `updatedBefore` and `oldestFirst` (#3260)
  def gained5(value: org.llm4s.agent.graph.ThreadQuery): Any = value match {
    case org.llm4s.agent.graph.ThreadQuery(first, _, _, _, _, _, _, _, _) => first
  }

  // AgentInput gained `media` (#3153)
  def gained6(value: org.llm4s.agent.graph.toolloop.AgentInput): Any = value match {
    case org.llm4s.agent.graph.toolloop.AgentInput(first, _, _, _) => first
  }

  // QueueEntry gained `crashes` (#3287), `retryAt` (#3257), `priority` (#3370) and `webhook` (#2447)
  def gained7(value: org.llm4s.agent.service.QueueEntry): Any = value match {
    case org.llm4s.agent.service.QueueEntry(first, _, _, _, _, _, _, _, _, _, _, _, _, _, _, _, _, _, _, _, _, _, _) => first
  }

  // TakeRequest gained `after` (#3096)
  def gained8(value: org.llm4s.agent.service.TakeRequest): Any = value match {
    case org.llm4s.agent.service.TakeRequest(first, _, _, _, _) => first
  }

  // RunQueueSettings gained `maxOpenPerThread` and `maxInputBytes` (#3095)
  def gained9(value: org.llm4s.agent.service.RunQueueSettings): Any = value match {
    case org.llm4s.agent.service.RunQueueSettings(first, _, _, _, _) => first
  }

  // Submission gained `maxOpenPerThread` and `maxInputBytes` (#3095), `priority` (#3370) and `webhook` (#2447)
  def gained10(value: org.llm4s.agent.service.Submission): Any = value match {
    case org.llm4s.agent.service.Submission(first, _, _, _, _, _, _, _, _, _, _, _) => first
  }

  // WorkerSettings gained `retryDelay` and `maxRetryDelay` (#3257) and `maxCrashes` (#3287)
  def gained11(value: org.llm4s.agent.service.WorkerSettings): Any = value match {
    case org.llm4s.agent.service.WorkerSettings(first, _, _, _, _, _, _, _, _, _, _, _) => first
  }

  // PostgresCheckpointerConfig gained `migrationTimeout` (#3089)
  def gained12(value: org.llm4s.agent.graph.postgres.PostgresCheckpointerConfig): Any = value match {
    case org.llm4s.agent.graph.postgres.PostgresCheckpointerConfig(first, _, _, _, _) => first
  }

  // JevConfig gained `apiKeyProvider` (#3107)
  def gained13(value: org.llm4s.jev.JevConfig): Any = value match {
    case org.llm4s.jev.JevConfig(_, first, _, _, _, _, _) => first
  }

  // AwsSecretsManagerSettings gained `allowCleartext` (#3102) and `staleOnError` (#3105)
  def gained14(value: org.llm4s.llmconnect.auth.aws.AwsSecretsManagerSettings): Any = value match {
    case org.llm4s.llmconnect.auth.aws.AwsSecretsManagerSettings(first, _, _, _, _, _, _, _, _, _) => first
  }

  // VaultSettings gained `allowCleartext` (#3102), `tokenSource` (#3104) and `staleOnError` (#3105)
  def gained15(value: org.llm4s.llmconnect.auth.vault.VaultSettings): Any = value match {
    case org.llm4s.llmconnect.auth.vault.VaultSettings(first, _, _, _, _, _, _, _, _, _, _, _) => first
  }

  // GraphQAConfig gained `maxQueryDepth`, `maxCompositeSteps` and `maxPaths` (#2974), `maxEntities`, `maxPropertyChars` and
  // `maxContextTokens` (#2975) and `maxNodeCitations` and `maxEdgeCitations` (#2979)
  def gained16(value: org.llm4s.knowledgegraph.query.GraphQAConfig): Any = value match {
    case org.llm4s.knowledgegraph.query.GraphQAConfig(first, _, _, _, _, _, _, _, _, _, _, _, _, _, _) => first
  }

  // GraphRAGConfig gained `routeToHybrid` (#3336), `summaryConcurrency` and `summaryStore` (#2981)
  def gained17(value: org.llm4s.knowledgegraph.graphrag.GraphRAGConfig): Any = value match {
    case org.llm4s.knowledgegraph.graphrag.GraphRAGConfig(first, _, _, _, _, _, _, _, _, _) => first
  }

  // Not positional patterns: left as they are.
  def isOpenAI(value: Any): Boolean = value match {
    case _: OpenAIConfig => true
    case _               => false
  }

  def minimal(apiKey: Secret, model: ModelName): OpenAIConfig = OpenAIConfig(apiKey, model)

  // TraceEvent.CompletionReceived and TraceEvent.ToolExecuted gained `span` (#2950)
  def completionModel(event: TraceEvent): Option[ModelName] = event match {
    case TraceEvent.CompletionReceived(_, model, _, _, _, _, _, _, _, _, _, _, _, _, _, _, _) => Some(model)
    case TraceEvent.ToolExecuted(name, _, _, _, _, _, _, _) => Some(ModelName(name))
    case _ => None
  }
}
