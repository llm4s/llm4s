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

The graph question-answering pipeline (`GraphQAPipeline`, `GraphQueryTranslator`) describes the graph to the model from
`GraphStore.schema`: at most 50 node labels, relationship types and property keys per label by default
(`maxSchemaEntries`), saying when it cut a list, so the prompt stays bounded on a large graph. A store backed by a
database overrides `schema` with bounded reads, as `Neo4jGraphStore` does; the default loads the graph.

### Build the graph at ingest and keep it in step with the documents

`withGraphStore` alone does not build the graph: ingest writes nothing to the store, so either fill it yourself (with
`MultiDocumentGraphBuilder`, using the RAG document ids as the `DocumentSource` ids) or turn on graph extraction,
which is off by default because it costs model calls for every document:

```scala
import org.llm4s.knowledgegraph.extraction.ExtractionConfig

val config = RAGConfig.default
  .withGraphStore(graphStore)
  .withGraphExtraction(ExtractionConfig()) // the LLM client given with .withLLM extracts each document
```

Each document `ingestText`, `ingestBytes`, `ingest`, `sync` or `refresh` takes in then has its entities and relations
extracted into the graph store, each node and edge recording the document in its
[provenance](knowledge-graph#remove-or-replace-a-document). Ingesting a document again replaces what its earlier
version contributed. With entity linking on (the default), a document is linked against the whole stored graph, read
once per document, so an entity two documents mention is one node citing both. A failed extraction fails that
document's ingest, so the next `sync` tries it again. `ingestChunks` extracts nothing, and graph extraction is refused
on a pipeline with a search index, because GraphRAG does not filter the graph by collection or principal yet.

Whether or not ingest built the graph, the document lifecycle keeps it in step by provenance:

- `deleteDocument(id)`, and the documents `sync` deletes, remove what only that document contributed; an entity other
  documents also mention stays, citing them. An element with no recorded provenance is never touched.
- `clear()` (and `refresh`, which clears first) deletes every element that records provenance, and keeps the rest.
- GraphRAG caches the graph and its communities on the first query. Each of these changes drops that cache, so the
  next query sees the graph as it now is. After writing to the graph store some other way, call `rag.refreshGraph()`.

## Data pipelines

Calling a model from a batch or streaming job rather than a request handler:

- **[Spark and Databricks](spark)** - Enrich a DataFrame from a Spark job: a client per partition, `ReliableClient`, errors as data
- **[Apache Flink](flink)** - Enrich a Flink 2.x stream from Scala 3: `AsyncDataStream`, a client per task built in `open()`, dead letters as a side output
- **[Kafka](kafka)** - Enrich a Kafka topic with fs2-kafka: bounded concurrency, retries, a dead-letter topic, offsets committed after the produce
