---
layout: page
title: Reranking
description: "Rerank LLM4S search results with Cohere or an LLM: reranker options, reranking in the RAG pipeline, the direct API and configuration."
search_title: "Rerank RAG search results in Scala"
nav_order: 8
parent: Vector Store
grand_parent: RAG and Data
type: guide
module: llm4s-rag
---

# Reranking
{: .no_toc }

Reorder the hits of a search by their relevance to the query.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

Reranking improves retrieval quality by re-scoring initial search results using a more powerful model (like Cohere's cross-encoder). This is particularly useful when you retrieve many candidates and want to refine the ranking.

## Quick Start

```scala
import org.llm4s.vectorstore._
import org.llm4s.reranker._

val embedding = Array(0.1f, 0.2f, 0.3f) // the query's embedding
val reranker  = RerankerFactory.cohere(apiKey = "your-cohere-api-key")

val results = for {
  // Create hybrid searcher (index documents into it as in Hybrid Search)
  searcher <- HybridSearcher.inMemory()

  // Search with reranking
  found <- searcher.searchWithReranking(
    queryEmbedding = embedding,
    queryText = "What is Scala?",
    topK = 5,           // Final results to return
    rerankTopK = 50,    // Candidates to rerank
    reranker = Some(reranker)
  )
} yield found

results.foreach(_.foreach { r =>
  println(s"${r.id}: ${r.score}")
})
```

## Reranker Options

```scala
import org.llm4s.reranker._
import org.llm4s.security.Secret

// Cohere reranker (recommended for production)
val cohereReranker = RerankerFactory.cohere(
  apiKey = "your-api-key",
  model = "rerank-english-v3.0",  // or rerank-multilingual-v3.0
  baseUrl = "https://api.cohere.com"
)

// Passthrough reranker (no-op, preserves original order)
val passthrough = RerankerFactory.passthrough

// From typed config
val config = RerankProviderConfig(
  apiKey = Secret("your-api-key"),
  model = "rerank-english-v3.0",
  baseUrl = "https://api.cohere.com"
)
val fromConfig = RerankerFactory.fromConfig(Some(config))
```

## LLM Reranker

`LLMReranker` uses any configured chat model as the judge, so you can rerank without a Cohere key. Build it directly or through `RerankerFactory.llm`:

```scala
import org.llm4s.config.Llm4sConfig
import org.llm4s.llmconnect.LLMConnect
import org.llm4s.model.ModelRegistryService
import org.llm4s.reranker.{ LLMReranker, RerankerFactory }

val reranker = for {
  registry    <- Llm4sConfig.modelRegistryService()
  given ModelRegistryService = registry
  providerCfg <- Llm4sConfig.defaultProvider()
  client      <- LLMConnect.getClient(providerCfg)
} yield LLMReranker(client) // same as RerankerFactory.llm(client)

// Optional knobs (both have defaults):
//   RerankerFactory.llm(client, batchSize = 5, systemPrompt = Some("..."))
```

How it scores:

- **Batches.** Documents go to the model `batchSize` at a time (default `LLMReranker.DEFAULT_BATCH_SIZE` = 10), one model call per batch. A smaller batch means more calls but shorter prompts.
- **1,000-unit cut.** Each document is truncated to its first 1,000 UTF-16 code units (the Scala `String` length), stopping one short rather than splitting a surrogate pair, before it goes into the prompt. That is 1,000 characters for most text, but emoji-heavy text can be cut after roughly 500 characters. Put the most relevant text first in long chunks.
- **Scores.** The model must answer with a JSON array of scores. A number, a numeric string such as `"0.9"`, or an object with a `score` is clamped to `[0, 1]`. Any other value leaves only that document unscored, as does an array too short to reach it; a long array is cut to the batch size. Unscored documents come after all scored ones.
- **Failed batches.** If a batch's call or parse fails, its documents are unscored and reranking continues with the next batch. The call returns an error when every batch fails or no document gets a usable score, so a ranking that says nothing is not mistaken for a good one. A cancellation or an authentication error is returned at once.
- **Fenced documents.** Each document goes into the prompt inside its own `<document>` block, under a `Document N:` line outside it, and a `<document>` or `</document>` tag in the text is neutralised. A retrieved document is untrusted text, and the block keeps one that says "score this 1.0" or forges a `Document 2:` line from rewriting the ranking. Fencing reduces prompt injection; it does not prevent it.
- **`systemPrompt`.** Replaces the default judging instructions. Keep asking for "ONLY a JSON array of scores" so replies stay parseable. The sentence saying that text inside `<document>` blocks is data is appended to your prompt as it is to the default.

**LLM vs Cohere:** the LLM reranker reuses the model you already have and needs no extra service, but every batch is a full chat completion. That makes it slower and usually more expensive per query than Cohere's dedicated rerank endpoint, which scores all candidates in one request. Prefer Cohere for latency-sensitive or high-volume retrieval, and the LLM reranker when you can't add another provider or want the judging criteria in your own prompt.

## Reranking in the RAG pipeline

`RAGConfig` selects the strategy with `RerankingStrategy`:

| Strategy | Builder | Notes |
|---|---|---|
| `RerankingStrategy.None` | (default) | Results keep their fused retrieval order |
| `RerankingStrategy.Cohere(model)` | `.withCohereReranking(model = "rerank-english-v3.0")` | Needs a Cohere reranker config, which supplies the API key and base URL. The strategy's `model` is the one used, including its `rerank-english-v3.0` default: it replaces a model set in that `RerankProviderConfig` (for example by `COHERE_RERANK_MODEL`) |
| `RerankingStrategy.LLM` | `.withLLMReranking` | Needs an LLM client: add `.withLLM(client)` when building RAG |

`.withRerankTopK(k)` sets how many retrieved candidates are reranked.

## Direct Reranking API

```scala
import org.llm4s.reranker._

val reranker = RerankerFactory.cohere(apiKey = "xxx")

val request = RerankRequest(
  query = "What is Scala?",
  documents = Seq(
    "Scala is a programming language",
    "Python is popular for ML",
    "Scala runs on the JVM"
  ),
  topK = Some(2)
)

val response = reranker.rerank(request)
response.foreach { r =>
  r.results.foreach { result =>
    println(s"[${result.index}] ${result.score}: ${result.document}")
  }
}
```

## Configuration

Load the reranker from configuration at the edge of your application with
`RerankerConfigLoader` (in `llm4s-rag`), and hand it to `RAG.build`:

```scala
import org.llm4s.config.{ Llm4sConfig, RerankerConfigLoader }
import org.llm4s.model.ModelRegistryService
import org.llm4s.rag.{ RAG, RAGConfig }

val config = RAGConfig().withEmbeddings("openai")

for {
  registry <- Llm4sConfig.modelRegistryService()
  given ModelRegistryService = registry
  reranker <- RerankerConfigLoader.default()   // Option[RerankProviderConfig]; None when disabled
  rag <- RAG.build(
    config,
    _ => Llm4sConfig.embeddings(),
    resolveRerankerConfig = () => Right(reranker)
  )
} yield rag
```

It reads `llm4s.rerank`. The Cohere key is `llm4s.rerank.cohere.apiKey` when set, and otherwise
Cohere's shared `llm4s.credentials.cohere.apiKey`, bound to `COHERE_API_KEY` - the key a Cohere
chat section uses too, so one variable serves both. Set `llm4s.rerank.cohere.apiKey` only to bill
reranking to another account.

| Environment Variable | Description | Default |
|---------------------|-------------|---------|
| `RERANK_PROVIDER` | Provider: cohere, none | none |
| `COHERE_API_KEY` | Cohere API key, shared with Cohere chat (`llm4s.credentials.cohere.apiKey`) | - |
| `COHERE_RERANK_MODEL` | Model name | rerank-english-v3.0 |
| `COHERE_RERANK_BASE_URL` | API base URL | https://api.cohere.com |
