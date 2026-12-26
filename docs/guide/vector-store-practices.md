---
layout: page
title: Vector Store Best Practices
description: "Run an LLM4S vector store well: resources, batch operations, errors, metadata design, the store contract suites and each backend's performance."
nav_order: 10
parent: Vector Store
grand_parent: RAG and Data
type: guide
module: llm4s-rag
---

# Vector Store Best Practices
{: .no_toc }

Resources, batches, errors and metadata, testing a store, and how each backend performs.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

## Best Practices

### Resource Management

Always close stores when done:

```scala
import org.llm4s.vectorstore._

val count = VectorStoreFactory.inMemory().flatMap { store =>
  // Use scala.util.Using for automatic cleanup
  scala.util.Using.resource(new java.io.Closeable {
    def close(): Unit = store.close()
  }) { _ =>
    store.count() // Use the store
  }
}
```

### Batch Operations

Use batch operations for efficiency:

```scala
// Good - single batch call
store.upsertBatch(records)

// Less efficient - individual calls
records.foreach(store.upsert)
```

### Error Handling

All operations return `Result[A]`:

```scala
store.search(embeddingVector, topK = 10) match {
  case Right(results) =>
    results.foreach(r => println(r.score))
  case Left(error) =>
    println(s"Search failed: ${error.formatted}")
}

// Or use for-comprehension
for {
  results <- store.search(embeddingVector, topK = 10)
  count <- store.count()
} yield (results, count)
```

### Metadata Design

Design metadata for your filtering needs:

```scala
// Good - filterable metadata
VectorRecord(
  id = "doc-1",
  embedding = embeddingVector,
  metadata = Map(
    "type" -> "article",
    "source" -> "wikipedia",
    "lang" -> "en",
    "year" -> "2024"
  )
)

// Then filter efficiently
store.search(
  embeddingVector,
  topK = 10,
  filter = Some(Equals("type", "article").and(Equals("lang", "en")))
)
```

---

## Testing a store with the contract suites

`llm4s-rag-testkit` (Experimental) holds the behaviour the `VectorStore` and `KeywordIndex` traits promise, as
ScalaTest suites: `VectorStoreContract` and `KeywordIndexContract`. Every store in this repository runs them, the SQLite
stores in the testkit's own tests and Postgres, Qdrant, Elasticsearch, OpenSearch, Redis and Valkey in `modules/it`.
A store of your own proves itself the same way:

```scala
// libraryDependencies += "org.llm4s" %% "llm4s-rag-testkit" % llm4sVersion % Test
import org.llm4s.vectorstore.{ SQLiteVectorStore, VectorStore }
import org.llm4s.vectorstore.testkit.VectorStoreContract
import org.scalatest.funsuite.AnyFunSuite

class MyVectorStoreContractSpec extends AnyFunSuite with VectorStoreContract {
  protected def newStore(): VectorStore                = SQLiteVectorStore.inMemory().fold(e => fail(e.formatted), identity)
  protected def releaseStore(store: VectorStore): Unit = store.close()
}
```

A store refuses a filter that it cannot run with a `ValidationError` on the field `filter`, so that a
[hybrid search](hybrid-search#when-one-leg-fails) returns the error and does not answer from its other leg.

`newStore()` returns a fresh, empty store for each case and `releaseStore` disposes of it. Keep any state the two
share in an `object`, not a field of the spec: the cases are registered while the suite is constructed.

The cases cover reads and writes on empty, populated and cleared stores; the filter matrix
(`MetadataFilterMatrix`: `Equals`, `Contains`, `HasKey`, `In`, `And`, `Or`, `Not`, nested) in `list`, `count`,
`search` and `deleteByFilter`; metadata holding quotes, escapes, control characters and unicode; search order,
`topK`, the filter applied before the cut, and scores of `(1 + cos) / 2`; zero vectors and a wrong dimension; `list`
order and paging; and batches past a statement's parameter limit or a server's request limit. `KeywordIndexContract`
adds re-indexing and queries with quotes, operators, hyphens, stopwords and non-Latin text.

A store that fails a case because of a known defect names it in `knownFailures`, with its issue: the case still runs,
is reported pending while it fails, and fails once it passes, so the fix removes the entry. A store that cannot run a
case at all names it in `unsupported`, with the reason, and it is cancelled.

## Performance Considerations

### SQLite Backend

The SQLite backend is suitable for:
- Development and testing
- Small to medium datasets (~100K vectors)
- Single-machine deployments
- Scenarios where simplicity is preferred

**Limitations:**
- Vector similarity computed in Scala (not hardware-accelerated)
- All candidate vectors loaded into memory during search
- No built-in sharding or replication

### pgvector Backend

PostgreSQL with pgvector is ideal for:
- Production workloads with existing PostgreSQL infrastructure
- Medium to large datasets (millions of vectors)
- Teams familiar with PostgreSQL operations
- Applications requiring ACID transactions

**Features:**
- HNSW indexing for fast approximate nearest neighbor search
- Connection pooling with HikariCP
- Native vector operations in PostgreSQL
- Excellent SQL tooling and monitoring

**Setup:**
```bash
# Enable pgvector extension
psql -c "CREATE EXTENSION IF NOT EXISTS vector;"
```

### Qdrant Backend

Qdrant is recommended for:
- High-performance production workloads
- Large-scale deployments (billions of vectors)
- Cloud-native architectures
- Teams wanting managed vector database service

**Features:**
- Cloud-native architecture with horizontal scaling
- REST and gRPC APIs
- Rich filtering on payload fields
- Snapshot and backup capabilities
- Managed cloud offering available

**Setup:**
```bash
# Local development with Docker
docker run -p 6333:6333 qdrant/qdrant

# Or use Qdrant Cloud for production
```

### Choosing a Backend

| Requirement | Recommended Backend |
|-------------|---------------------|
| Development/testing | SQLite (in-memory) |
| Single-machine production | SQLite (file-based) |
| Existing PostgreSQL | pgvector |
| Existing Elasticsearch or OpenSearch cluster | `ElasticsearchVectorStore` / `OpenSearchVectorStore` |
| Full PostgreSQL hybrid RAG | pgvector + PgKeywordIndex |
| High-scale production | Qdrant |
| Managed service | Qdrant Cloud |

**Note:** For hybrid search with PostgreSQL, use `HybridSearcher.pgvectorShared()` or `RAGConfig.withPgHybrid()` to run both vector and keyword search against a single PostgreSQL database. This provides simplified operations, shared connection pooling, and ACID guarantees.
