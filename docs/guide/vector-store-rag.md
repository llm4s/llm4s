---
layout: page
title: Vector Stores in the RAG Pipeline
description: "Back the LLM4S RAG pipeline with any VectorStore and KeywordIndex, a complete RAG example, and measuring and benchmarking the answers' quality."
nav_order: 6
parent: Vector Store
grand_parent: RAG and Data
type: guide
module: llm4s-rag
---

# Vector Stores in the RAG Pipeline
{: .no_toc }

Put a vector store behind the RAG pipeline, and measure what the pipeline answers.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

## Any store in the RAG pipeline

`RAGConfig` builds a pgvector, SQLite or in-memory store from its own settings. Any other `VectorStore` - Qdrant,
Elasticsearch, OpenSearch, Redis, or one of your own - backs the whole pipeline (ingestion, `sync`, re-ingest,
search, reranking, answers and tracing) through `withVectorStore`; `withKeywordIndex` does the same for the keyword
leg:

```scala
import org.llm4s.rag.{ RAG, RAGConfig }
import org.llm4s.types.Result
import org.llm4s.vectorstore.{ KeywordIndex, VectorStoreFactory }

def qdrantPipeline(build: RAGConfig => Result[RAG]): Result[Unit] =
  for {
    store    <- VectorStoreFactory.qdrant()     // the caller's: RAG.close() leaves it open
    keywords <- KeywordIndex.inMemory()         // empty after a restart: see "A keyword index in memory"
    rag      <- build(RAG.builder().withVectorStore(store).withKeywordIndex(keywords))
    _        <- rag.ingestText("Qdrant keeps the vectors.", "doc-1")
    _         = rag.close()                     // closes what the pipeline built
    _         = store.close()                   // the stores are yours to close
    _         = keywords.close()
  } yield ()
```

- **Ownership.** A store you pass is yours: `RAG.close()` does not close it, so the same store can back several
  pipelines, and you close it after the last. A store the pipeline built from its settings is the pipeline's, and
  `RAG.close()` closes it. `RAG.clear()` and the deletes a sync makes act on your store like any other.
- **The other leg.** With only `withVectorStore`, the keyword index is a SQLite one at `keywordIndexPath`, else in
  memory; with only `withKeywordIndex`, the vector store is the pgvector, SQLite or in-memory one the settings name.
  Over Elasticsearch or OpenSearch, keep the keyword leg on the same cluster with `ElasticsearchKeywordIndex` or
  `OpenSearchKeywordIndex`, each over an index of its own
  ([Elasticsearch](vector-store-elasticsearch#keyword-search-for-hybrid-rag),
  [OpenSearch](vector-store-opensearch#keyword-search-for-hybrid-rag)).
- **A keyword index in memory.** It starts empty in every process, so beside a store that outlives the process
  (yours, or pgvector without `withPgHybrid`) keyword search finds none of the documents indexed before a restart:
  hybrid search ranks them by vectors alone, and keyword-only search finds nothing. The pipeline logs a warning when
  it builds such a keyword index itself; one you pass, as in the example above, is yours to keep in step, and gets no
  warning. Give the keyword leg a store that outlives the process too (`withKeywordIndex` with a durable index,
  such as [`RedisKeywordIndex`](vector-store-redis#keyword-search-for-hybrid-rag) beside a `RedisVectorStore`,
  `keywordIndexPath` or `withPgHybrid`), or search with `vectorOnly`.
- **Rebuilding the keyword index.** `rag.rebuildKeywordIndex()` indexes every chunk the vector store holds into the
  keyword index, from its stored content and metadata, and returns how many it indexed. Run it before the pipeline
  serves or ingests, with no other process writing to the store: a chunk deleted or re-ingested while it runs can
  have its old text put back, and nothing removes it later. It skips a chunk whose entry is already identical, so a
  second run is quick, and it never removes an entry for a chunk the vector store no longer holds, which matters for
  a durable keyword index. The stores in llm4s are read by cursor, all of them however large; a store of your own is
  read by `list` offset, which fails on one that caps how far `list` reads (as Elasticsearch, OpenSearch and Redis do
  past 10,000 records): give such a pipeline a durable keyword index instead.
- **Precedence.** `withVectorStore` replaces `withSQLite`, `withPgVector` and `withPgHybrid`, and each of those, set
  later, replaces it; `withPgHybrid`'s Postgres keyword index is built only beside its own pgvector store, so to use
  `PgKeywordIndex` with another vector store, pass it to `withKeywordIndex`.

Replacing a re-ingested document's chunks needs `get`, `getBatch`, `count` with a filter and `deleteBatch` to behave
as `VectorStoreContract` specifies; every store in the [Vector Store](vector-store) guide passes it, and `RAGOverQdrantSpec`, `RAGOverElasticsearchSpec`,
`RAGOverOpenSearchSpec` and `RAGOverRedisSpec` in `modules/it` (`@Docker` tier) run the pipeline over each. Valkey's
`valkey-search` answers no filtered `count`, so the pipeline's counts and re-ingest do not work on it.

## Integration with RAG Pipeline

### Complete RAG Example

```scala
import org.llm4s.config.Llm4sConfig
import org.llm4s.llmconnect.{ EmbeddingClient, LLMConnect }
import org.llm4s.llmconnect.config.{ EmbeddingModelConfig, ModelDimensionRegistry }
import org.llm4s.llmconnect.model.{ Completion, Conversation, EmbeddingRequest, InputPurpose, UserMessage }
import org.llm4s.model.ModelRegistryService
import org.llm4s.types.Result
import org.llm4s.vectorstore._

val documents = Seq(
  "Scala is a programming language",
  "LLM4S provides LLM integration",
  "Vector stores enable semantic search"
)
val query = "What is Scala?"

val response: Result[Completion] = for {
  registry <- Llm4sConfig.modelRegistryService()
  given ModelRegistryService = registry

  // 1. Create embedding client and vector store
  embeddingConfig <- Llm4sConfig.embeddings()
  model           <- Llm4sConfig.textEmbeddingModel() // the same model, with its dimensions
  embeddingClient <- EmbeddingClient.from(embeddingConfig)
  vectorStore     <- VectorStoreFactory.inMemory()

  // 2. Ingest documents: one request, one vector per document, in order
  embedded <- embeddingClient.embed(EmbeddingRequest(documents, model))
  records = documents.zip(embedded.embeddings).zipWithIndex.map { case ((doc, vector), idx) =>
    VectorRecord(id = s"doc-$idx", embedding = vector.map(_.toFloat).toArray, content = Some(doc))
  }
  _ <- vectorStore.upsertBatch(records)

  // 3. Query with retrieval
  queried  <- embeddingClient.embed(EmbeddingRequest(Seq(query), model, InputPurpose.Query))
  relevant <- vectorStore.search(queried.embeddings.flatten.map(_.toFloat).toArray, topK = 3)

  // 4. Augment prompt with context
  context = relevant.map(_.record.content.getOrElse("")).mkString("\n")
  prompt = s"""Based on the following context:
$context

Answer this question: $query"""

  // 5. Generate response
  providerConfig <- Llm4sConfig.defaultProvider()
  llm            <- LLMConnect.getClient(providerConfig)
  completion     <- llm.complete(Conversation(Seq(UserMessage(prompt))))
} yield completion
```

## Measuring RAG Quality

Once you have a RAG pipeline, use the evaluation framework to measure and improve retrieval quality.

### Quick Evaluation

Given an `LLMClient` to judge with (`client`), an `EmbeddingClient` (`embedder`) and its `EmbeddingModelConfig`
(`embeddingModel`):

```scala
import org.llm4s.rag.evaluation._

val evaluator = new RAGASEvaluator(client, embedder, embeddingModel)
val metrics = for {
  sample <- EvalSample.of( // a Left, not an exception, if the answer is empty
    question = "What is Scala?",
    answer = "Scala is a programming language that runs on the JVM.", // your pipeline's answer
    contexts = Seq("Scala is a programming language", "Scala runs on the JVM"), // the chunks it retrieved
    groundTruth = Some("Scala is a programming language.")
  )
  result <- evaluator.evaluate(sample)
} yield result

metrics.foreach { m =>
  println(s"RAGAS Score: ${m.ragasScore}")
  m.getMetric("faithfulness").foreach(f => println(s"Faithfulness: ${f.score}"))
}
```

### Benchmarking Different Configurations

Compare chunking strategies, fusion methods, and embedding providers:

```bash
# Compare fusion strategies
sbt "samples/runMain org.llm4s.samples.rag.BenchmarkExample --suite fusion"

# Compare chunking strategies
sbt "samples/runMain org.llm4s.samples.rag.BenchmarkExample --suite chunking"
```

**See the full [RAG Evaluation Guide](rag-evaluation) for:**
- RAGAS metrics explained (faithfulness, relevancy, precision, recall)
- Running benchmarks programmatically
- Optimization workflow and best practices
- Actual benchmark results and recommendations
