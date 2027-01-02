package org.llm4s.scalafix

import scala.meta._
import scalafix.v1._

/**
 * A positional pattern on a type that gained fields since 0.5.1 binds them with `_`.
 *
 * Every field added since 0.5.1 to a public case class or enum case is appended after the old ones, so a pattern that
 * binds the old fields by position gets one `_` per new field: `case ServiceError(message, status, provider,
 * requestId)` becomes `case ServiceError(message, status, provider, requestId, _)` (#2266). `AgentStatus.Suspended`
 * and the `RunEvent` cases that gained fields are not here: each now holds one growth-safe class (#2781), so a
 * positional pattern on one is rewritten by hand to read its fields by name. Nor is `TraceEvent.ErrorOccurred`, whose
 * first field is no longer the exception (#2800): read `message`, `errorType` and `cause` by name. A pattern with 0.6.0's arity gets a `_` for each
 * field added since 0.6.0 (`Completion` is not here: its extractor also lost two fields, so `CompletionFromMessage`
 * rewrites a pattern on it):
 * `ModelCapabilities` gains the five thinking and effort fields (#2115) and `supportsSamplingParams` (#2909),
 * `TraceEvent.CompletionReceived`'s fourteen gain `servedTier` (#2750), `TokenUsage`'s six gain
 * `longCacheCreationTokens` and `ModelPricing`'s fifteen `cacheCreationInputTokenCostAbove1hr` (#2115),
 * `CompletionOptions`'s nine gain `promptCache` (#2115) and `serviceTier` (#2726; its eighth, `budgetTokens`, is now
 * `thinking`, which `ThinkingReplacesBudgetTokens` reports), `TurnState` gains `cut` (#2613) and `RAGConfig`
 * `completionOptions` (#2715), `documentRegistry` (#2714), `questionCondenser` (#2733), `legFailurePolicy` (#2995), `embeddingBatching` (#3001) and `answerContext` (#3024). `AgentResult`'s six, the same in
 * 0.5.1 and 0.6.0, gain `runUsage` (#2922). A pattern with any other number of arguments is left
 * alone.
 *
 * [[Llm4sMigrateFrom_1_0]] runs it with [[PositionalPatternsGainFields.arity10]], which lists what each type gained
 * since 1.0.0.
 */
class PositionalPatternsGainFields(maps: List[Map[String, (Int, Int)]])
    extends SemanticRule("PositionalPatternsGainFields") {

  /** The rule of 0.5.x and 0.6.x code: [[PositionalPatternsGainFields.arity]] and [[PositionalPatternsGainFields.arity06]]. */
  def this() = this(PositionalPatternsGainFields.since05)

  override def description: String =
    "Adds a _ for each field appended since llm4s 0.5.1 (or 0.6.0) to positional patterns on the types that gained fields"

  override def fix(implicit doc: SemanticDocument): Patch =
    doc.tree.collect { case p: Pat.Extract =>
      val args = p.argClause.values
      Migration
        .symbolOf(p.fun)
        .map(s => Migration.owner(s))
        .flatMap(PositionalPatternsGainFields.gained(maps, _, args.size))
        .collect {
          case added if args.nonEmpty && !args.exists(_.is[Pat.SeqWildcard]) => Patch.addRight(args.last, ", _" * added)
        }
        .getOrElse(Patch.empty)
    }.asPatch
}

object PositionalPatternsGainFields {

  /**
   * Each type's extractor arity on main among the types that gained fields in a minor release, by its 1.0.0 symbol.
   * Every map below takes such a type from its arity in its release to this one, in one pass (a pass cannot chain
   * 9 to 11 to 14: its patches are all computed on the original tree), so the next field gained is one change here,
   * which every umbrella picks up. `ModelMetadata` is in only [[arity10]]: 0.5.1's and 0.6.0's had ten fields, two of
   * them since removed, so a pattern on it is not widened by a `_`.
   */
  private val current: Map[String, Int] = Map(
    "org/llm4s/llmconnect/config/OpenAIConfig"                  -> 14,
    "org/llm4s/model/ModelMetadata"                             -> 9,
    "org/llm4s/agent/graph/Commit"                              -> 9,
    "org/llm4s/agent/graph/RunOrigin"                           -> 7,
    "org/llm4s/agent/graph/ClaimRequest"                        -> 4,
    "org/llm4s/agent/graph/RunResumedDetails"                   -> 5,
    "org/llm4s/agent/Suspension"                                -> 7,
    "org/llm4s/agent/agui/AguiInput"                            -> 10,
    "org/llm4s/agent/agui/AguiOptions"                          -> 12,
    "org/llm4s/agent/graph/tool/ToolQuestion"                   -> 3,
    "org/llm4s/agent/graph/toolloop/ToolQuestionRequest"        -> 8,
    "org/llm4s/agent/memory/MemoryBounds"                       -> 3,
    "org/llm4s/agent/memory/PostgresMemoryStore.Config"         -> 9,
    "org/llm4s/agent/memory/ConsolidationConfig"                -> 3,
    "org/llm4s/agent/harness/memory/MemoryRecall"               -> 4,
    "org/llm4s/agent/harness/memory/MemoryConsolidation"        -> 3,
    "org/llm4s/rag/RAGConfig"                                   -> 36,
    "org/llm4s/rag/RAGAnswerContext"                            -> 5,
    "org/llm4s/rag/loader/DirectoryLoader"                      -> 9,
    "org/llm4s/rag/RAGAnswerResult"                             -> 8,
    "org/llm4s/chunking/ChunkMetadata"                          -> 7,
    "org/llm4s/rag/evaluation/EvalResult"                       -> 5,
    "org/llm4s/rag/evaluation/EvalSummary"                      -> 5,
    "org/llm4s/toolapi/builtin/filesystem/FileConfig"           -> 6,
    "org/llm4s/toolapi/builtin/filesystem/WriteConfig"          -> 7,
    "org/llm4s/toolapi/builtin/filesystem/ReadFileResult"       -> 6,
    "org/llm4s/toolapi/builtin/core/DateTimeResult"             -> 7,
    "org/llm4s/toolapi/builtin/http/HTTPResult"                 -> 11,
    "org/llm4s/trace/TraceEvent.CompletionReceived"             -> 17,
    "org/llm4s/trace/TraceEvent.ToolExecuted"                   -> 8,
    "org/llm4s/trace/TraceEvent.EmbeddingUsageRecorded"         -> 8,
    "org/llm4s/trace/TraceEvent.CostRecorded"                   -> 7,
    "org/llm4s/trace/TraceEvent.RAGOperationCompleted"          -> 9,
    "org/llm4s/llmconnect/config/AnthropicConfig"               -> 11,
    "org/llm4s/llmconnect/config/OllamaConfig"                  -> 7,
    "org/llm4s/llmconnect/config/VertexAIConfig"                -> 11,
    "org/llm4s/toolapi/StringSchema"                            -> 5,
    "org/llm4s/agent/graph/SweepPolicy"                         -> 4,
    "org/llm4s/agent/graph/ThreadQuery"                         -> 9,
    "org/llm4s/agent/graph/toolloop/AgentInput"                 -> 4,
    "org/llm4s/agent/service/QueueEntry"                        -> 23,
    "org/llm4s/agent/service/TakeRequest"                       -> 5,
    "org/llm4s/agent/service/RunQueueSettings"                  -> 5,
    "org/llm4s/agent/service/Submission"                        -> 12,
    "org/llm4s/agent/service/WorkerSettings"                    -> 12,
    "org/llm4s/agent/graph/postgres/PostgresCheckpointerConfig" -> 5,
    "org/llm4s/jev/JevConfig"                                   -> 7,
    "org/llm4s/llmconnect/auth/aws/AwsSecretsManagerSettings"   -> 10,
    "org/llm4s/llmconnect/auth/vault/VaultSettings"             -> 12,
    "org/llm4s/knowledgegraph/query/GraphQAConfig"              -> 15,
    "org/llm4s/knowledgegraph/graphrag/GraphRAGConfig"          -> 10,
    "org/llm4s/mcp/MCPTool"                                     -> 5,
    "org/llm4s/mcp/MCPServerConfig"                             -> 7,
    "org/llm4s/mcp/MCPServerOptions"                            -> 11,
    "org/llm4s/mcp/StdioTransport"                              -> 5,
    "org/llm4s/mcp/SSETransport"                                -> 3,
    "org/llm4s/mcp/StreamableHTTPTransport"                     -> 3,
    "org/llm4s/imagegeneration/GeneratedImage"                  -> 10,
    "org/llm4s/config/BraveSearchToolConfig"                    -> 5,
    "org/llm4s/config/DuckDuckGoSearchToolConfig"               -> 4,
    "org/llm4s/config/ExaSearchToolConfig"                      -> 6,
    "org/llm4s/imagegeneration/ImageRateLimitError"             -> 2,
    "org/llm4s/imagegeneration/OpenAIConfig"                    -> 5,
    "org/llm4s/imagegeneration/HuggingFaceConfig"               -> 5,
    "org/llm4s/imagegeneration/StabilityAIConfig"               -> 5,
    "org/llm4s/imagegeneration/StableDiffusionConfig"           -> 5,
    "org/llm4s/imageprocessing/config/OpenAIVisionConfig"       -> 7,
    "org/llm4s/imageprocessing/config/AnthropicVisionConfig"    -> 7,
    "org/llm4s/imageprocessing/config/GeminiVisionConfig"       -> 7,
    "org/llm4s/imageprocessing/ImageAnalysisResult"             -> 8,
    "org/llm4s/speech/config/STTConfig"                         -> 6,
    "org/llm4s/speech/config/TTSConfig"                         -> 7,
    "org/llm4s/knowledgegraph/extraction/ExtractionConfig"      -> 7,
    "org/llm4s/knowledgegraph/extraction/SourceTrackedGraph"    -> 5,
    "org/llm4s/knowledgegraph/query/GraphQuery.FindPath"        -> 4,
    "org/llm4s/knowledgegraph/query/GraphQueryResult"           -> 5,
    "org/llm4s/knowledgegraph/graphrag/GraphHybridSearchResult" -> 5,
    "org/llm4s/knowledgegraph/neo4j/Neo4jGraphStore.Config"     -> 6,
    "org/llm4s/rag/loader/CrawlerConfig"                        -> 14,
    "org/llm4s/rag/loader/SyncStats"                            -> 6,
    "org/llm4s/rag/benchmark/BenchmarkRunnerOptions"            -> 6,
    "org/llm4s/rag/permissions/pg/MigrationStats"               -> 5,
    "org/llm4s/rag/permissions/SearchIndex.PgConfig"            -> 9,
    "org/llm4s/vectorstore/PgKeywordIndex.Config"               -> 10,
    "org/llm4s/vectorstore/SQLiteKeywordIndex.Config"           -> 3,
    "org/llm4s/llmconnect/config/LangfuseConfig"                -> 8,
    "org/llm4s/llmconnect/config/OpenTelemetryConfig"           -> 5,
    "org/llm4s/shared/ExecuteCommandResponse"                   -> 7,
    "org/llm4s/shared/GetWorkspaceInfoResponse"                 -> 6,
    "org/llm4s/shared/WorkspaceSandboxConfig"                   -> 15
  )

  /** `old` (a type's arity in some release) as `(old, current)` pairs. */
  private def toCurrent(old: Map[String, Int]): Map[String, (Int, Int)] =
    old.map { case (owner, before) => owner -> (before -> current(owner)) }

  /**
   * Each type's extractor arity in 0.5.1 and on main, by its 0.5.1 symbol. Found by comparing every case class and
   * enum case of the 0.5.1 sources of core, the provider modules, rag and agent with main; in each, the new fields
   * follow the old ones. `ServiceError` had a hand-written four-field `unapply`, which is gone. A type whose arity was
   * the same in 0.6.0 as in 0.5.1 is here, not in [[arity06]], so a pattern written against either release matches.
   * `CompletionOptions`' eighth field changed type as well (`budgetTokens` became `thinking`): the added `_` keeps a
   * pattern that ignores the eighth compiling.
   */
  val arity: Map[String, (Int, Int)] = Map(
    "org/llm4s/error/ServiceError"                                  -> (4  -> 5),
    "org/llm4s/agent/AgentResult"                                   -> (6  -> 7),
    "org/llm4s/agent/events/ModelCallCompleted"                     -> (6  -> 11),
    "org/llm4s/agent/events/ToolExecuted"                           -> (5  -> 6),
    "org/llm4s/agent/graph/Checkpoint"                              -> (10 -> 11),
    "org/llm4s/agent/graph/Observer"                                -> (2  -> 3),
    "org/llm4s/agent/graph/RunBudgets"                              -> (3  -> 4),
    "org/llm4s/agent/graph/RunConfig"                               -> (8  -> 10),
    "org/llm4s/agent/graph/toolloop/TurnState"                      -> (5  -> 6),
    "org/llm4s/agent/harness/HarnessProfile"                        -> (12 -> 13),
    "org/llm4s/config/ProvidersConfigModel.NamedProviderConfig"     -> (8  -> 9),
    "org/llm4s/llmconnect/LlmClientOptions"                         -> (2  -> 3),
    "org/llm4s/llmconnect/model/CompletionOptions"                  -> (9  -> 11),
    "org/llm4s/llmconnect/model/TokenUsage"                         -> (6  -> 7),
    "org/llm4s/llmconnect/config/AzureConfig"                       -> (7  -> 10),
    "org/llm4s/llmconnect/config/CohereConfig"                      -> (6  -> 8),
    "org/llm4s/llmconnect/config/DeepSeekConfig"                    -> (6  -> 8),
    "org/llm4s/llmconnect/config/EmbeddingProviderConfig"           -> (4  -> 6),
    "org/llm4s/llmconnect/config/GeminiConfig"                      -> (6  -> 9),
    "org/llm4s/llmconnect/config/MistralConfig"                     -> (6  -> 8),
    "org/llm4s/llmconnect/config/OpenAICompatibleConfig"            -> (9  -> 11),
    "org/llm4s/llmconnect/config/ZaiConfig"                         -> (6  -> 8),
    "org/llm4s/llmconnect/provider/OpenAICompatibleClient.Settings" -> (8  -> 9),
    "org/llm4s/llmconnect/spi/ProviderConfigSpec"                   -> (8  -> 9),
    "org/llm4s/llmconnect/spi/ProviderFeatures"                     -> (2  -> 3),
    "org/llm4s/model/ModelCapabilities"                             -> (18 -> 24),
    "org/llm4s/model/ModelPricing"                                  -> (15 -> 16),
    "org/llm4s/model/TransformationResult"                          -> (3  -> 4),
    "org/llm4s/reranker/RerankProviderConfig"                       -> (3  -> 4),
    "org/llm4s/toolapi/SafeParameterExtractor"                      -> (1  -> 2),
    "org/llm4s/toolapi/ToolRetryPolicy"                             -> (3  -> 5),
    "org/llm4s/trace/TraceEvent.AgentRunEnded"                      -> (7  -> 14),
    "org/llm4s/trace/TraceEvent.CompletionReceived"                 -> (5  -> 17),
    "org/llm4s/trace/TraceEvent.CustomEvent"                        -> (3  -> 4),
    "org/llm4s/trace/TraceEvent.CostRecorded"                       -> (6  -> 7),
    "org/llm4s/trace/TraceEvent.EmbeddingUsageRecorded"             -> (5  -> 8),
    "org/llm4s/trace/TraceEvent.RAGOperationCompleted"              -> (7  -> 9),
    "org/llm4s/trace/TraceEvent.TokenUsageRecorded"                 -> (4  -> 5),
    "org/llm4s/vectorstore/VectorStoreFactory.Config"               -> (4  -> 5)
  ) ++ toCurrent(
    Map(
      "org/llm4s/llmconnect/config/OpenAIConfig"           -> 9,
      "org/llm4s/rag/RAGConfig"                            -> 25,
      "org/llm4s/agent/graph/Commit"                       -> 6,
      "org/llm4s/agent/graph/ClaimRequest"                 -> 3,
      "org/llm4s/chunking/ChunkMetadata"                   -> 6,
      "org/llm4s/llmconnect/config/AnthropicConfig"        -> 7,
      "org/llm4s/llmconnect/config/OllamaConfig"           -> 5,
      "org/llm4s/llmconnect/config/VertexAIConfig"         -> 8,
      "org/llm4s/agent/graph/tool/ToolQuestion"            -> 2,
      "org/llm4s/agent/graph/toolloop/ToolQuestionRequest" -> 7
    )
  )

  /**
   * Each type's extractor arity in 0.6.0 and on main, where 0.6.0's differs from 0.5.1's: a pattern written against
   * 0.6.0 does not have 0.5.1's arity, so the two maps never both match.
   */
  val arity06: Map[String, (Int, Int)] = Map(
    "org/llm4s/agent/events/ModelCallCompleted"     -> (8  -> 11),
    "org/llm4s/trace/TraceEvent.CompletionReceived" -> (14 -> 17)
  ) ++ toCurrent(
    Map(
      "org/llm4s/llmconnect/config/OpenAIConfig"    -> 11,
      "org/llm4s/agent/graph/Commit"                -> 8,
      "org/llm4s/llmconnect/config/AnthropicConfig" -> 10,
      "org/llm4s/llmconnect/config/OllamaConfig"    -> 6,
      "org/llm4s/llmconnect/config/VertexAIConfig"  -> 10
    )
  )

  /**
   * Each type's extractor arity in 1.0.0 and on main, for the types that gained fields in 1.x, by their 1.0.0 symbol:
   * `OpenAIConfig` gained `api`, `reasoningSummary` and `keepReasoning`, `ModelMetadata` `supportedEndpoints` (#2900),
   * `MemoryBounds` `owner`, `PostgresMemoryStore.Config` `tenant` and `embeddingDimensions` (#3032, #3034, #3037),
   * `ConsolidationConfig` `maxMemoriesScanned`, `MemoryRecall` `excludeCurrentThread` and `scope`, `MemoryConsolidation`
   * `interval` (#3040), `RAGConfig` `legFailurePolicy` (#2995), `embeddingBatching` (#3001), `answerContext` (#3024), `graphExtraction` (#2980), `diversification` (#4643) and `chunkContextualizer` (#4674), `RAGAnswerResult`
   * `citations`, `droppedForBudget` and `droppedAsDuplicates` (#3024), `EvalResult` `failedMetrics` and
   * `EvalSummary` `failures` (#3017), `Commit` `id`
   * (#3262), `ClaimRequest` `id` (#3338), `RunResumedDetails` `skipped` and `edited` (#1749), `Suspension` `taskCalls` (#2451) and `clientCalls` (#3457), `ToolQuestion` and `ToolQuestionRequest` `answerSchema` (#3456), `WriteConfig` `blockedPaths` and `blockedNames` (#3055), `DateTimeResult` `rfc3339` and `epochSeconds`
   * (#3065), `HTTPResult` `binary` (#3057), `ChunkMetadata` `sectionHeadings` (#3010), and `TraceEvent.CompletionReceived`
   * and `TraceEvent.ToolExecuted` `span` (#2950) and `agentContent` (#3459), `TraceEvent.EmbeddingUsageRecorded`,
   * `TraceEvent.CostRecorded` and `TraceEvent.RAGOperationCompleted` `span` (#4416), `RunOrigin` `background` (#2452),
   * `AnthropicConfig` `headers` (#3133), `OllamaConfig` `headers` (#4570),
   * `VertexAIConfig` `baseUrl` (#3134), `StringSchema` `pattern` (#2954),
   * `SweepPolicy` `threadAge` and `ThreadQuery` `updatedBefore` and `oldestFirst` (#3260), `AgentInput` `media`
   * (#3153), `QueueEntry` `crashes` (#3287), `retryAt` (#3257), `priority` (#3370) and `webhook` (#2447),
   * `TakeRequest` `after` (#3096), `RunQueueSettings` `maxOpenPerThread` and `maxInputBytes` (#3095), `Submission`
   * the same two (#3095), `priority` (#3370) and `webhook` (#2447), `WorkerSettings` `retryDelay` and `maxRetryDelay`
   * (#3257) and `maxCrashes` (#3287), `PostgresCheckpointerConfig` `migrationTimeout` (#3089), `JevConfig`
   * `apiKeyProvider` (#3107), `AwsSecretsManagerSettings` `allowCleartext` (#3102) and `staleOnError` (#3105),
   * `VaultSettings` `allowCleartext` (#3102), `tokenSource` (#3104) and `staleOnError` (#3105), `GraphQAConfig`
   * `maxQueryDepth`, `maxCompositeSteps` and `maxPaths` (#2974), `maxEntities`, `maxPropertyChars` and
   * `maxContextTokens` (#2975) and `maxNodeCitations` and `maxEdgeCitations` (#2979), and `GraphRAGConfig`
   * `routeToHybrid` (#3336) and `summaryConcurrency` and `summaryStore` (#2981), and, in the modules outside the
   * frozen tier (agent-tools, mcp, image, speech, knowledgegraph, knowledgegraph-neo4j, rag, observability, workspace-shared), `MCPTool` `outputSchema`, `MCPServerConfig` `onToolChange`, `toolPrefix` and `resourceTool` (#4224), `MCPServerOptions` `allowedHosts`, `allowedOrigins`, `sessionIdleTimeout`, `maxSessions` and `instructions` (#4353), `StdioTransport` `env`, `workingDirectory` and `inheritEnvironment`, `SSETransport` `http`, `StreamableHTTPTransport` `http`, `GeneratedImage` `quality` and `usage`, `ImageRateLimitError` `retryAfter` (#4569), `BraveSearchToolConfig` and `ExaSearchToolConfig` `timeout`, `DuckDuckGoSearchToolConfig` `timeout`, `maxResults` and `safeSearch` (#4559), `imagegeneration.OpenAIConfig` `apiKeyProvider`, `HuggingFaceConfig` `apiKeyProvider`, `StabilityAIConfig` `apiKeyProvider`, `StableDiffusionConfig` `apiKeyProvider`, `OpenAIVisionConfig` `maxOutputTokens` and `apiKeyProvider`, `AnthropicVisionConfig` `maxOutputTokens` and `apiKeyProvider`, `GeminiVisionConfig` `maxOutputTokens` and `apiKeyProvider`, `ImageAnalysisResult` `usage`, `STTConfig` `apiKeyProvider`, `TTSConfig` `apiKeyProvider`, `ExtractionConfig` `maxChunkChars`, `maxDisambiguationCandidates` and `disambiguationBatchSize`, `SourceTrackedGraph` `propertyConflicts`, `GraphQuery.FindPath` `direction`, `GraphQueryResult` `missingNodeIds`, `GraphHybridSearchResult` `communities`, `Neo4jGraphStore.Config` `connectionTimeout`, `CrawlerConfig` `maxCrawlDelay`, `SyncStats` `failed` and `failures`, `BenchmarkRunnerOptions` `maxConcurrentExperiments` and `evaluatorOptions`, `MigrationStats` `vectorsSkipped`, `SearchIndex.PgConfig` `keywordSearch` and `PgKeywordIndex.Config` `url` and `searchOptions` (#4291), `SQLiteKeywordIndex.Config` `tokenizer`, `LangfuseConfig` `captureContent`, `OpenTelemetryConfig` `protocol` (#4573), `ExecuteCommandResponse` `outOfMemory`, `GetWorkspaceInfoResponse` `protocolVersion` and `runnerVersion`, `WorkspaceSandboxConfig` `trustedLaunchers`, `readExecPaths`, `inheritedVariables`, `maxConcurrentCommands`, `commandMemoryBytes`, `commandPidsLimit` and `commandCpus`. Three of these also changed a field in place, which no `_` mends: `GeminiVisionConfig`'s two timeouts became `FiniteDuration`s and `ImageAnalysisResult.confidence` an `Option` (#3147), and `MigrationStats.defaultCollectionId` was renamed `collectionId`. 0.7.0 had the same arities, so
   * [[Llm4sMigrateFrom_0_7]] and [[Llm4sMigrateFrom_1_0]] both run this map.
   */
  val arity10: Map[String, (Int, Int)] = toCurrent(
    Map(
      "org/llm4s/llmconnect/config/OpenAIConfig"                  -> 11,
      "org/llm4s/model/ModelMetadata"                             -> 8,
      "org/llm4s/agent/graph/Commit"                              -> 8,
      "org/llm4s/agent/graph/RunOrigin"                           -> 6,
      "org/llm4s/agent/graph/ClaimRequest"                        -> 3,
      "org/llm4s/agent/graph/RunResumedDetails"                   -> 3,
      "org/llm4s/agent/Suspension"                                -> 5,
      "org/llm4s/agent/graph/tool/ToolQuestion"                   -> 2,
      "org/llm4s/agent/graph/toolloop/ToolQuestionRequest"        -> 7,
      "org/llm4s/agent/memory/MemoryBounds"                       -> 2,
      "org/llm4s/agent/memory/PostgresMemoryStore.Config"         -> 7,
      "org/llm4s/agent/memory/ConsolidationConfig"                -> 2,
      "org/llm4s/agent/harness/memory/MemoryRecall"               -> 2,
      "org/llm4s/agent/harness/memory/MemoryConsolidation"        -> 2,
      "org/llm4s/rag/RAGConfig"                                   -> 28,
      "org/llm4s/rag/loader/DirectoryLoader"                      -> 6,
      "org/llm4s/rag/RAGAnswerResult"                             -> 5,
      "org/llm4s/chunking/ChunkMetadata"                          -> 6,
      "org/llm4s/rag/evaluation/EvalResult"                       -> 4,
      "org/llm4s/rag/evaluation/EvalSummary"                      -> 4,
      "org/llm4s/toolapi/builtin/filesystem/FileConfig"           -> 4,
      "org/llm4s/toolapi/builtin/filesystem/WriteConfig"          -> 4,
      "org/llm4s/toolapi/builtin/filesystem/ReadFileResult"       -> 5,
      "org/llm4s/toolapi/builtin/core/DateTimeResult"             -> 5,
      "org/llm4s/toolapi/builtin/http/HTTPResult"                 -> 10,
      "org/llm4s/trace/TraceEvent.CompletionReceived"             -> 15,
      "org/llm4s/trace/TraceEvent.ToolExecuted"                   -> 6,
      "org/llm4s/trace/TraceEvent.EmbeddingUsageRecorded"         -> 7,
      "org/llm4s/trace/TraceEvent.CostRecorded"                   -> 6,
      "org/llm4s/trace/TraceEvent.RAGOperationCompleted"          -> 8,
      "org/llm4s/llmconnect/config/AnthropicConfig"               -> 10,
      "org/llm4s/llmconnect/config/OllamaConfig"                  -> 6,
      "org/llm4s/llmconnect/config/VertexAIConfig"                -> 10,
      "org/llm4s/toolapi/StringSchema"                            -> 4,
      "org/llm4s/agent/graph/SweepPolicy"                         -> 3,
      "org/llm4s/agent/graph/ThreadQuery"                         -> 7,
      "org/llm4s/agent/graph/toolloop/AgentInput"                 -> 3,
      "org/llm4s/agent/service/QueueEntry"                        -> 19,
      "org/llm4s/agent/service/TakeRequest"                       -> 4,
      "org/llm4s/agent/service/RunQueueSettings"                  -> 3,
      "org/llm4s/agent/service/Submission"                        -> 8,
      "org/llm4s/agent/service/WorkerSettings"                    -> 9,
      "org/llm4s/agent/graph/postgres/PostgresCheckpointerConfig" -> 4,
      "org/llm4s/jev/JevConfig"                                   -> 6,
      "org/llm4s/llmconnect/auth/aws/AwsSecretsManagerSettings"   -> 8,
      "org/llm4s/llmconnect/auth/vault/VaultSettings"             -> 9,
      "org/llm4s/knowledgegraph/query/GraphQAConfig"              -> 7,
      "org/llm4s/knowledgegraph/graphrag/GraphRAGConfig"          -> 7,
      "org/llm4s/mcp/MCPTool"                                     -> 4,
      "org/llm4s/mcp/MCPServerConfig"                             -> 4,
      "org/llm4s/mcp/MCPServerOptions"                            -> 6,
      "org/llm4s/mcp/StdioTransport"                              -> 2,
      "org/llm4s/mcp/SSETransport"                                -> 2,
      "org/llm4s/mcp/StreamableHTTPTransport"                     -> 2,
      "org/llm4s/imagegeneration/GeneratedImage"                  -> 8,
      "org/llm4s/config/BraveSearchToolConfig"                    -> 4,
      "org/llm4s/config/DuckDuckGoSearchToolConfig"               -> 1,
      "org/llm4s/config/ExaSearchToolConfig"                      -> 5,
      "org/llm4s/imagegeneration/ImageRateLimitError"             -> 1,
      "org/llm4s/imagegeneration/OpenAIConfig"                    -> 4,
      "org/llm4s/imagegeneration/HuggingFaceConfig"               -> 4,
      "org/llm4s/imagegeneration/StabilityAIConfig"               -> 4,
      "org/llm4s/imagegeneration/StableDiffusionConfig"           -> 4,
      "org/llm4s/imageprocessing/config/OpenAIVisionConfig"       -> 5,
      "org/llm4s/imageprocessing/config/AnthropicVisionConfig"    -> 5,
      "org/llm4s/imageprocessing/config/GeminiVisionConfig"       -> 5,
      "org/llm4s/imageprocessing/ImageAnalysisResult"             -> 7,
      "org/llm4s/speech/config/STTConfig"                         -> 5,
      "org/llm4s/speech/config/TTSConfig"                         -> 6,
      "org/llm4s/knowledgegraph/extraction/ExtractionConfig"      -> 4,
      "org/llm4s/knowledgegraph/extraction/SourceTrackedGraph"    -> 4,
      "org/llm4s/knowledgegraph/query/GraphQuery.FindPath"        -> 3,
      "org/llm4s/knowledgegraph/query/GraphQueryResult"           -> 4,
      "org/llm4s/knowledgegraph/graphrag/GraphHybridSearchResult" -> 4,
      "org/llm4s/knowledgegraph/neo4j/Neo4jGraphStore.Config"     -> 5,
      "org/llm4s/rag/loader/CrawlerConfig"                        -> 13,
      "org/llm4s/rag/loader/SyncStats"                            -> 4,
      "org/llm4s/rag/benchmark/BenchmarkRunnerOptions"            -> 4,
      "org/llm4s/rag/permissions/pg/MigrationStats"               -> 4,
      "org/llm4s/rag/permissions/SearchIndex.PgConfig"            -> 8,
      "org/llm4s/vectorstore/PgKeywordIndex.Config"               -> 8,
      "org/llm4s/vectorstore/SQLiteKeywordIndex.Config"           -> 2,
      "org/llm4s/llmconnect/config/LangfuseConfig"                -> 7,
      "org/llm4s/llmconnect/config/OpenTelemetryConfig"           -> 4,
      "org/llm4s/shared/ExecuteCommandResponse"                   -> 6,
      "org/llm4s/shared/GetWorkspaceInfoResponse"                 -> 4,
      "org/llm4s/shared/WorkspaceSandboxConfig"                   -> 8
    )
  )

  /**
   * Each type's extractor arity in 1.1.0 and on main, where 1.1.0's differs from both 1.0.0's and main's: a pattern
   * written against 1.1.0 does not have 1.0.0's arity, so this and [[arity10]] never both match. [[Llm4sMigrateFrom_1_0]] reads both.
   */
  val arity11: Map[String, (Int, Int)] = toCurrent(
    Map(
      "org/llm4s/agent/Suspension"                  -> 6,
      "org/llm4s/agent/agui/AguiInput"              -> 8,
      "org/llm4s/agent/agui/AguiOptions"            -> 10,
      "org/llm4s/mcp/MCPServerConfig"               -> 6,
      "org/llm4s/mcp/MCPServerOptions"              -> 10,
      "org/llm4s/rag/RAGAnswerContext"              -> 4,
      "org/llm4s/rag/RAGConfig"                     -> 34,
      "org/llm4s/vectorstore/PgKeywordIndex.Config" -> 9
    )
  )

  /** The maps the rule of [[Llm4sMigrateFrom_0_5]] and [[Llm4sMigrateFrom_0_6]] reads. */
  private[scalafix] val since05: List[Map[String, (Int, Int)]] = List(arity, arity06)

  /** The number of fields a pattern of `size` arguments on `owner` lacks, if a map in `maps` has its arity. */
  def gained(maps: List[Map[String, (Int, Int)]], owner: String, size: Int): Option[Int] =
    maps.flatMap(_.get(owner)).collectFirst { case (before, after) if before == size => after - before }
}
