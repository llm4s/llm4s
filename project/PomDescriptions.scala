import sbt._

/**
 * The one-sentence description in the POM of every published `llm4s-*` artifact.
 *
 * A POM `<description>` is what Maven Central's search, IDE dependency pickers and dependency-management
 * tools show next to an artifact name. Every artifact used to publish its own name as its description
 * (`llm4s-core` described as "llm4s-core"), which tells a reader nothing about what to pick.
 *
 * The descriptions live in one table, so a reviewer reads them side by side, and `check` (run by
 * `sbt publishedArtifactsCheck`) fails the build for a published artifact that has no description of its
 * own, repeats another's, or only repeats its name. A new module therefore has to say what it is before it
 * can be released: a Maven Central release cannot be amended (`docs/reference/release.md`).
 *
 * Wording rule: say what the module provides, in one sentence, from what is on `main`.
 */
object PomDescriptions {

  /** Artifact name (without the Scala binary suffix) to its description. */
  val byArtifact: Map[String, String] = Map(
    "llm4s-agent" ->
      "Agent runtime for LLM4S: agents, guardrails, handoffs, a typed graph runtime, streaming and an assistant.",
    "llm4s-agent-agui" ->
      "AG-UI protocol support for LLM4S agents: a run's events as AG-UI events and SSE frames, interrupts included.",
    "llm4s-agent-checkpoint-sqlite" ->
      "SQLite checkpoint store for the LLM4S graph runtime: durable threads, restart and recovery, fenced run claims.",
    "llm4s-agent-checkpoint-postgres" ->
      "PostgreSQL checkpoint store for the LLM4S graph runtime: threads shared across machines, fenced run claims by the database clock.",
    "llm4s-agent-a2a" ->
      "A2A (Agent2Agent) for LLM4S agents: the agent card, tasks on threads, streamed answers and input-required over JSON-RPC.",
    "llm4s-agent-memory" ->
      "Semantic memory for LLM4S agents: recall before a turn, recording and consolidation after it, replay-safe across recovery.",
    "llm4s-agent-testkit" ->
      "Test suite for authors of LLM4S checkpoint stores: the Checkpointer contract, including run-claim leases and fencing.",
    "llm4s-agent-tools" ->
      "Built-in tools for LLM4S agents: core utilities, file system, HTTP, shell and web search.",
    "llm4s-anthropic" ->
      "Anthropic Claude chat provider for LLM4S, built on the Anthropic Java SDK.",
    "llm4s-spiffe" -> "SPIFFE Workload API identity tokens for llm4s workload identity.",
    "llm4s-zio-http" ->
      "Mountable ZIO HTTP routes for a chat completion and a streamed one, with the HTTP status and Retry-After of every LLMError.",
    "llm4s-azure-identity" ->
      "Microsoft Entra ID for LLM4S's Azure OpenAI provider: keyless DefaultAzureCredential or any TokenCredential.",
    "llm4s-bedrock" ->
      "AWS Bedrock chat and embedding provider for LLM4S, using the Converse, ConverseStream and InvokeModel APIs.",
    "llm4s-capabilities" ->
      "Capability-typed LLM4S clients: check a model's capabilities once, and passing a client not checked for one fails to compile.",
    "llm4s-cohere" ->
      "Cohere embedding provider for LLM4S.",
    "llm4s-core" ->
      "Core of LLM4S, a Scala 3 toolkit for LLM applications: Result-based errors, the LLM client and provider SPI, the tool-calling API, context management and the tracing contract.",
    "llm4s-doctor" ->
      "Setup checker for LLM4S applications: JDK, configuration, provider module, API key and an optional live call.",
    "llm4s-effect" ->
      "cats-effect integration for LLM4S: the LLM client and agent calls as IO.",
    "llm4s-eval" ->
      "Evaluation for LLM4S: datasets of cases with stable ids, read and written as JSONL and versioned by content.",
    "llm4s-gemini" ->
      "Google chat providers for LLM4S: the Gemini API and Vertex AI.",
    "llm4s-image" ->
      "Image generation and image vision and processing clients for LLM4S.",
    "llm4s-java-api" ->
      "Java-friendly facade over LLM4S: a client, an agent and a conversation builder for Java callers.",
    "llm4s-java-rag" ->
      "Java-friendly facade over LLM4S RAG: ingest documents and ask questions answered with their sources, from Java.",
    "llm4s-reactor" ->
      "Reactor adapter for the LLM4S Java facade: a model's streamed reply as a Flux of its text, with backpressure and cancellation.",
    "llm4s-jev" ->
      "Client for TypeSafe's Jev decision model for LLM4S: typed yes/no, choice and score answers to questions about a state.",
    "llm4s-jina" ->
      "Jina AI embedding provider for LLM4S.",
    "llm4s-jlama" ->
      "In-process local model provider for LLM4S on Jlama: a first answer with no API key and no model server.",
    "llm4s-knowledgegraph" ->
      "Knowledge graph model, storage, query and LLM-based extraction for LLM4S.",
    "llm4s-knowledgegraph-neo4j" ->
      "Neo4j graph store for the LLM4S knowledge graph.",
    "llm4s-knowledgegraph-postgres" ->
      "PostgreSQL graph store for the LLM4S knowledge graph, beside pgvector RAG in the same database.",
    "llm4s-mcp" ->
      "Model Context Protocol (MCP) client, server and transports for LLM4S.",
    "llm4s-media" ->
      "Shared media vocabulary for LLM4S: media types and categories, with no I/O and no third-party dependencies.",
    "llm4s-memory" ->
      "Agent memory for LLM4S: memory managers with in-memory and SQLite stores.",
    "llm4s-memory-postgres" ->
      "Postgres and pgvector store for LLM4S agent memory.",
    "llm4s-memory-testkit" ->
      "Test suites for authors of LLM4S memory stores: the MemoryStore and TransactionalMemoryStore contracts.",
    "llm4s-observability" ->
      "Tracing backends for LLM4S: Langfuse, a trace collector and store, and a cost tracker.",
    "llm4s-observability-micrometer" ->
      "Micrometer metrics for LLM4S: a MetricsCollector that records requests, tokens, cost, errors and retries in a MeterRegistry.",
    "llm4s-observability-otel" ->
      "OpenTelemetry tracing backend for LLM4S.",
    "llm4s-observability-prometheus" ->
      "Prometheus metrics collector and metrics endpoint for LLM4S.",
    "llm4s-ollama" ->
      "Ollama chat and embedding provider for LLM4S.",
    "llm4s-openai" ->
      "OpenAI, Azure OpenAI and Requesty chat providers and OpenAI embeddings for LLM4S.",
    "llm4s-openai-compatible" ->
      "Chat client for OpenAI-compatible APIs in LLM4S: DeepSeek, Z.ai, OpenRouter, Mistral, Cohere and any generic endpoint; also Mistral embeddings.",
    "llm4s-ox" ->
      "Direct-style LLM4S on JDK 21 virtual threads with Ox: streamed completions as a Flow, fan-out, races and retries.",
    "llm4s-pekko" ->
      "Apache Pekko Streams for LLM4S: LLM responses and agent runs as Sources, with backpressure and cancellation.",
    "llm4s-perplexity" ->
      "Perplexity Agent API chat provider for LLM4S: web search with citations.",
    "llm4s-prompt" ->
      "Compile-time checked prompt interpolators for LLM4S, with typed rendering and fenced untrusted input.",
    "llm4s-provider-testkit" ->
      "Test checks for authors of LLM4S provider modules: discovery, registration and the config-to-client round trip.",
    "llm4s-rag" ->
      "Retrieval-augmented generation for LLM4S: vector stores, chunking, reranking, evaluation and extraction.",
    "llm4s-rag-core" ->
      "The RAG pipeline for LLM4S, for applications that choose their own modules; llm4s-rag brings all of them.",
    "llm4s-rag-loader-api" ->
      "The contract for LLM4S document connectors: paged changes from a cursor, reading by id, and who may read each document.",
    "llm4s-rag-loader-testkit" ->
      "Test suite for authors of LLM4S document connectors: the SourceConnector contract.",
    "llm4s-rag-documents" ->
      "PDF, Word and other document parsing for LLM4S RAG, with Apache Tika, POI and PDFBox.",
    "llm4s-rag-s3" ->
      "Amazon S3 document loader and connector for LLM4S RAG, also for LocalStack and MinIO.",
    "llm4s-rag-testkit" ->
      "Test suites for authors of LLM4S vector stores and keyword indexes: the VectorStore and KeywordIndex contracts.",
    "llm4s-repl" ->
      "One-import helpers for trying LLM4S in the Scala CLI REPL, Metals worksheets and scripts: ask, extract, chat and pretty-printed history and usage.",
    "llm4s-scalafix" ->
      "Scalafix rules for LLM4S: semantic rewrites that migrate application code across the library's breaking changes, one umbrella rule per release.",
    "llm4s-schema-derivation" ->
      "JSON schemas for LLM4S structured output, derived from Scala 3 case classes and enums.",
    "llm4s-schema-iron" ->
      "JSON Schema bounds for LLM4S structured output and typed tools, derived from Iron refinement types.",
    "llm4s-secrets-aws" ->
      "AWS Secrets Manager API key provider for LLM4S: a provider's API key read with GetSecretValue, signed with SigV4 without the AWS SDK, and refreshed on an interval.",
    "llm4s-secrets-vault" ->
      "HashiCorp Vault API key provider for LLM4S: a provider's API key read from Vault's KV secrets engine and refreshed on an interval.",
    "llm4s-speech" ->
      "Speech-to-text and text-to-speech for LLM4S.",
    "llm4s-spring-ai" ->
      "Spring AI interop for LLM4S: an LLM4S client as a Spring AI ChatModel and EmbeddingModel, and a Spring AI ChatModel as an LLM4S client.",
    "llm4s-spring-boot-starter" ->
      "Spring Boot auto-configuration for the LLM4S Java client.",
    "llm4s-sttp" ->
      "An sttp 4 synchronous backend as the HTTP transport of the LLM4S provider clients.",
    "llm4s-tapir" ->
      "Tapir endpoints as LLM4S tools: each tool's parameter schema derived from its endpoint, called through sttp.",
    "llm4s-testkit" ->
      "Scriptable fake LLM client and recorded calls for testing applications built with LLM4S.",
    "llm4s-testkit-munit" ->
      "MUnit assertions for LLM4S outputs: semantic similarity, LLM-as-judge criteria and derived JSON schema conformance.",
    "llm4s-testkit-scalatest" ->
      "ScalaTest matchers for LLM4S outputs: semantic similarity, LLM-as-judge criteria and derived JSON schema conformance.",
    "llm4s-vectorstore-chroma" ->
      "Chroma vector store for LLM4S RAG: similarity search, metadata filters and batched upserts over the Chroma REST API v2.",
    "llm4s-vectorstore-elasticsearch" ->
      "Elasticsearch and OpenSearch vector stores for LLM4S RAG: kNN search (dense_vector, knn_vector), metadata filters and bulk upserts over the REST API.",
    "llm4s-vectorstore-redis" ->
      "Redis and Valkey vector store for LLM4S RAG: KNN search over a vector index with metadata filters, through Jedis.",
    "llm4s-voyage" ->
      "Voyage AI embedding provider for LLM4S.",
    "llm4s-watsonx" ->
      "IBM watsonx.ai chat provider for LLM4S.",
    "llm4s-workspace-client" ->
      "Client for LLM4S containerised workspaces: run commands and code tasks in a sandbox over WebSocket.",
    "llm4s-workspace-shared" ->
      "Shared protocol for LLM4S workspaces: the commands and JSON codec used between the workspace client and runner.",
    "llm4s-zio" ->
      "ZIO integration for LLM4S: ZIO wrappers for the LLM client and agent."
  )

  /** The description of a project: its entry in the table, or its own name when it has none (which `check` rejects). */
  def of(artifact: String): String = byArtifact.getOrElse(artifact, artifact)

  /** The problems with the descriptions of the published artifacts, one line each. Empty when there are none. */
  def problems(published: Seq[(String, String)]): Seq[String] = {
    val perArtifact = published.sortBy(_._1).flatMap { case (artifact, description) =>
      if (description.trim.isEmpty) Some(s"$artifact: the description is empty")
      else if (description.trim == artifact)
        Some(s"$artifact: the description only repeats the artifact name (no entry in project/PomDescriptions.scala)")
      else if (description.exists(c => c == '\n' || c == '\r')) Some(s"$artifact: the description spans several lines")
      else None
    }
    val repeated = published
      .groupBy(_._2.trim)
      .collect {
        case (description, artifacts) if description.nonEmpty && artifacts.size > 1 => (description, artifacts)
      }
      .toSeq
      .sortBy(_._1)
      .map { case (_, artifacts) =>
        s"${artifacts.map(_._1).sorted.mkString(", ")}: these artifacts share one description"
      }
    perArtifact ++ repeated
  }

  /**
   * @param projects (artifact name, whether `publish / skip` is set, description) for every project in the build
   */
  def check(projects: Seq[(String, Boolean, String)], log: Logger): Unit = {
    val published = projects.collect {
      case (name, false, description) if name.startsWith("llm4s-") => (name, description)
    }
    if (published.isEmpty)
      throw new MessageOnlyException("No published llm4s-* artifacts were found: the check read an empty project list.")

    val found = problems(published)
    log.info(s"Published artifacts: ${published.size}; with their own description: ${published.size - found.size}")
    if (found.nonEmpty)
      throw new MessageOnlyException(
        s"""${found.size} problem(s) with the POM descriptions of published artifacts:
           |${found.map("  " + _).mkString("\n")}
           |Give each published module its own one-sentence entry in project/PomDescriptions.scala.""".stripMargin
      )
  }
}
