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

  // DelegationConfig gained `background`; GeneralPurposeConfig gained its eligibility marker (#2452)
  def depthOf(config: org.llm4s.agent.delegation.DelegationConfig): Int = config match {
    case org.llm4s.agent.delegation.DelegationConfig(_, _, depth, _, _, _) => depth
  }
  def descriptionOf(config: org.llm4s.agent.harness.GeneralPurposeConfig): String = config match {
    case org.llm4s.agent.harness.GeneralPurposeConfig(description, _, _, _, _) => description
  }

  // RunResumedDetails gained `skipped` and `edited` (#1749)
  def answeredOf(details: RunResumedDetails): Vector[String] = details match {
    case RunResumedDetails(answered, _, _, _, _) => answered
  }

  // Suspension gained `taskCalls` (#2451)
  def approvalCount(suspension: Suspension): Int = suspension match {
    case Suspension(approvals, _, _, _, _, _) => approvals.size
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
