---
layout: page
title: RAG and Data
description: "RAG in LLM4S, guide by guide: loading, chunking, embedding, storing, retrieving, permissions and evaluation, plus the Spark, Flink and Kafka guides."
search_title: "RAG in Scala with LLM4S: overview of the guides"
parent: User Guide
nav_order: 300
has_children: true
---

# RAG and data pipelines

Retrieval-augmented generation (RAG) answers a question from your own documents: the documents are split into chunks,
each chunk is embedded as a vector and stored, and a question retrieves the closest chunks for the model to answer
from. This page says which guide covers which part.
{: .fs-6 .fw-300 }

The stores, hybrid search, reranking, chunking, the loaders and the `RAG` pipeline are in the `llm4s-rag` module; the
Elasticsearch and OpenSearch stores and the Redis and Valkey store are separate modules, named in the
[Vector Store](vector-store) guide. New to it? [RAG in Scala](../scala-ai/rag) builds the smallest pipeline first.

## The guides, by stage

| Stage | Guide | What it covers |
|-------|-------|----------------|
| Load | **[Document Loaders](document-loaders)** | Text, files, directories, URLs, a web crawl or S3 as a `DocumentLoader`; composing loaders; `ingest`, `sync` and `refresh`; SSRF protection and robots.txt |
| Embed | **[Embeddings](embeddings)** | Choosing a provider and model, creating an `EmbeddingClient`, embedding documents and queries, and keeping dimensions in step with the store |
| Chunk, store, search | **[Vector Store](vector-store)** | The `VectorStore` API and its backends, metadata filtering, hybrid search (keyword plus vector), reranking and document chunking |
| Follow relationships | **[Knowledge Graph](knowledge-graph)** | Building and querying graphs, extracting relationships from documents, and answering questions with graph context |
| Rewrite the query | **[Query Transformers](rag-query-transformers)** | Rewriting the user's query before it is embedded: `LLMQueryRewriter`, `IdentityTransformer`, chaining, error behaviour and your own transformer |
| Restrict | **[Permission-Based RAG](permission-based-rag)** | Collections, principals and document-level permissions, so that a query retrieves only what the user may read |
| Measure | **[RAG Evaluation](rag-evaluation)** | RAGAS metrics (faithfulness, answer relevancy, context precision and recall) and the benchmarking harness that compares chunking, fusion and embedding strategies |

## Putting the stages together

- **[Modular RAG Example](modular-rag-example)** - A sample with ingestion, retrieval and generation as separate modules
- **[RAG for Enterprise](patterns/rag-enterprise)** - One production pipeline: large document sets, hybrid search with reranking, permissions, evaluation and cost
- **[Java RAG](java-rag)** - Ingest documents and ask questions from Java with `llm4s-java-rag`: answers with their sources
- **[Caching](caching)** - Cache embeddings (exact) and model responses (semantic)
- **[RAG Benchmark Results](../reference/rag-benchmark-results)** - The RAG benchmarking harness and the results it produced

## Knowledge graphs (GraphRAG)

With a graph store (`RAGConfig.withGraphStore`) and a model, `RAG.queryWithGraphRAG` answers from the graph in the
mode `GraphRAG.route` picks: **Global** (community summaries) for a broad question ("overall", "themes",
"summarize", ...) or one that names no node, **Local** (a traversal from the nodes it names) otherwise. By default it
never picks **Hybrid**, which adds a query embedding and a vector search to the question; call
`queryWithGraphRAGMode(question, GraphRAGMode.Hybrid)` to run Hybrid for one question, or opt in for all of them:

```scala
import org.llm4s.knowledgegraph.graphrag.GraphRAGConfig
import org.llm4s.knowledgegraph.storage.InMemoryGraphStore
import org.llm4s.rag.RAGConfig

val graphStore = new InMemoryGraphStore() // or a JsonGraphStore, Neo4jGraphStore, ...
val config = RAGConfig.default
  .withGraphStore(graphStore)
  .withGraphRAG(GraphRAGConfig(routeToHybrid = true)) // questions that are not broad run Hybrid
```

### Community summaries: build them at ingest, keep them across restarts

Global search reads a model-written summary of every community of the graph; Local and Hybrid read the summaries of
the few communities they use. A query makes the summaries it needs and is missing, so the first Global question on a
large graph waits for one model call per community. Make them ahead of time instead, after writing the graph:

```scala
import java.nio.file.Paths
import org.llm4s.knowledgegraph.graphrag.{ CommunitySummaryStore, GraphRAGConfig }

val config = RAGConfig.default
  .withGraphStore(graphStore)
  .withGraphRAG(
    GraphRAGConfig(summaryConcurrency = 8) // at most 8 summary calls at once; the default is 4
      .withSummaryStore(CommunitySummaryStore.json(Paths.get("data/community-summaries.json")))
  )

// at ingest time, with `rag` built from `config`
rag.summarizeGraphCommunities() // Result[GraphCommunityHierarchy]
```

`summarizeGraphCommunities` (or `GraphRAG.summarizeCommunities` on a `GraphRAG` of your own) resumes: each summary is
kept as soon as it is made, so after a failure, such as a rate limit, calling it again asks the model only for the
rest, and a blank summary counts as made. A summary store keeps them beyond the instance, under a hash of each
community's members, their labels and properties and the edges among them: a new `RAG` or a restarted process reuses
every summary whose community is unchanged, and summarises only the communities whose content changed.
`CommunitySummaryStore.inMemory()` shares summaries within a process; implement `CommunitySummaryStore` (`get` and
`putAll`) to keep them in a database. The store is never your graph store. A query goes on without the store when the
store fails, and logs it; `summarizeGraphCommunities` returns the store's error.

The graph question-answering pipeline (`GraphQAPipeline`, `GraphQueryTranslator`) describes the graph to the model from
`GraphStore.schema`: at most 50 node labels, relationship types and property keys per label by default
(`maxSchemaEntries`), saying when it cut a list, so the prompt stays bounded on a large graph. A store backed by a
database overrides `schema` with bounded reads, as `Neo4jGraphStore` does; the default loads the graph.

To run communities, a global search, a local search and `route` in one JVM with no database or API key, use the
[OfflineGraphRAGExample](/examples/#offlinegraphragexample): it builds two clusters in an `InMemoryGraphStore` and answers
through a scripted model.

## Data pipelines

Calling a model from a batch or streaming job rather than a request handler:

- **[Spark and Databricks](spark)** - Enrich a DataFrame from a Spark job: a client per partition, `ReliableClient`, errors as data
- **[Apache Flink](flink)** - Enrich a Flink 2.x stream from Scala 3: `AsyncDataStream`, a client per task built in `open()`, dead letters as a side output
- **[Kafka](kafka)** - Enrich a Kafka topic with fs2-kafka: bounded concurrency, retries, a dead-letter topic, offsets committed after the produce
