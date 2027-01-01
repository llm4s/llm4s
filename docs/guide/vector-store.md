---
layout: page
title: Vector Store
description: "The VectorStore API for RAG and semantic search in Scala: in-memory, file, PostgreSQL with pgvector, Qdrant, Elasticsearch and OpenSearch stores."
search_title: "Vector stores for Scala RAG: pgvector, Qdrant and more"
parent: RAG and Data
nav_order: 302
grand_parent: User Guide
has_children: true
type: guide
module: [llm4s-vectorstore-chroma, llm4s-vectorstore-elasticsearch, llm4s-vectorstore-redis, llm4s-vectorstore-skunk, llm4s-rag-testkit]
---

# Vector Store
{: .no_toc }

Low-level vector storage abstraction for RAG and semantic search.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

## Overview

The {% include api.html t="org.llm4s.vectorstore.VectorStore" %} trait provides a backend-agnostic interface for storing and searching vector embeddings. This is the foundation layer for building RAG (Retrieval-Augmented Generation) applications.

The stores, hybrid search, reranking, chunking and the RAG pipeline are in `llm4s-rag`; Chroma, Elasticsearch, OpenSearch and
Redis are separate modules (below):

```sbt
libraryDependencies += "org.llm4s" %% "llm4s-rag" % "{{ site.data.project.latest_release }}"
```

**Key Features:**
- Backend-agnostic API supporting multiple vector databases
- Type-safe error handling with `Result[A]`
- Metadata filtering with composable DSL
- Batch operations for efficient bulk processing
- Built-in statistics and monitoring

**Current Backends:**
- **SQLite** - File-based or in-memory storage (default)
- **pgvector** - PostgreSQL with pgvector extension (production-ready); see [PostgreSQL with pgvector](vector-store-pgvector)
- **Qdrant** - Cloud-native vector database via REST API; see [Qdrant](vector-store-qdrant)
- **Elasticsearch** - `dense_vector` kNN search in a cluster you already run, in the separate module `llm4s-vectorstore-elasticsearch` (Experimental); see [Elasticsearch](vector-store-elasticsearch)
- **OpenSearch** - `knn_vector` search with the k-NN plugin, in the same module (Experimental); see [OpenSearch](vector-store-opensearch)
- **Redis and Valkey** - KNN search over a vector index in the Redis (Redis Stack, Redis 8+) or Valkey (`valkey-search`) you already run, in the separate module `llm4s-vectorstore-redis` (Experimental); see [Redis and Valkey](vector-store-redis)
- **Chroma** - Similarity search and metadata filtering over Chroma's REST API v2, in the separate module `llm4s-vectorstore-chroma` (Experimental); see [Chroma](vector-store-chroma)

**Keyword Backends (for [hybrid search](hybrid-search)):**
- **SQLite FTS5** - File-based or in-memory BM25 search (default)
- **PostgreSQL** - Native full-text search with tsvector/tsquery (production-ready)

---

## Quick Start

### In-Memory Store

```scala
import org.llm4s.vectorstore._

// Create an in-memory store
val store = VectorStoreFactory.inMemory().fold(
  e => throw new RuntimeException(s"Failed: ${e.formatted}"),
  identity
)

// Store a vector
val record = VectorRecord(
  id = "doc-1",
  embedding = Array(0.1f, 0.2f, 0.3f),
  content = Some("Hello world"),
  metadata = Map("type" -> "greeting")
)

store.upsert(record)

// Search for similar vectors
val results = store.search(
  queryVector = Array(0.1f, 0.2f, 0.3f),
  topK = 5
)

// A Result: Right(hits), or Left(error)
results.foreach(_.foreach { scored =>
  println(s"${scored.record.id}: ${scored.score}")
})

// Clean up
store.close()
```

### File-Based Store

```scala
import org.llm4s.vectorstore._

// Create a persistent store
val store = VectorStoreFactory.sqlite("/path/to/vectors.db").fold(
  e => throw new RuntimeException(s"Failed: ${e.formatted}"),
  identity
)

// Use the store...

store.close()
```

### Other backends

Each backend has its own page: [PostgreSQL with pgvector](vector-store-pgvector), [Qdrant](vector-store-qdrant),
[Elasticsearch](vector-store-elasticsearch), [OpenSearch](vector-store-opensearch) and
[Redis and Valkey](vector-store-redis). Any of them can back the RAG pipeline:
[Vector Stores in the RAG Pipeline](vector-store-rag).

Moved: <a id="postgresql-with-pgvector"></a>[PostgreSQL with pgvector](vector-store-pgvector), <a id="sharing-your-applications-connection-pool"></a>[Sharing your application's connection pool](vector-store-pgvector#sharing-your-applications-connection-pool), <a id="qdrant"></a>[Qdrant](vector-store-qdrant), <a id="elasticsearch"></a>[Elasticsearch](vector-store-elasticsearch), <a id="opensearch"></a>[OpenSearch](vector-store-opensearch), <a id="redis-and-valkey"></a>[Redis and Valkey](vector-store-redis), <a id="any-store-in-the-rag-pipeline"></a>[Any store in the RAG pipeline](vector-store-rag#any-store-in-the-rag-pipeline).

---

## Core Concepts

### VectorRecord

A `VectorRecord` represents a single entry in the vector store:

```scala
final case class VectorRecord(
  id: String,                          // Unique identifier
  embedding: Array[Float],             // Vector embedding
  content: Option[String] = None,      // Optional text content
  metadata: Map[String, String] = Map.empty  // Key-value metadata
)
```

**Creating Records:**

```scala
// With explicit ID
val record1 = VectorRecord(
  id = "doc-123",
  embedding = Array(0.1f, 0.2f, 0.3f),
  content = Some("Document text"),
  metadata = Map("source" -> "wiki", "lang" -> "en")
)

// With auto-generated ID
val record2 = VectorRecord.create(
  embedding = Array(0.1f, 0.2f, 0.3f),
  content = Some("Another document")
)

// Add metadata fluently
val record3 = VectorRecord("id", Array(1.0f))
  .withMetadata("key1", "value1")
  .withMetadata(Map("key2" -> "value2", "key3" -> "value3"))
```

### ScoredRecord

Search results include similarity scores:

```scala
final case class ScoredRecord(
  record: VectorRecord,
  score: Double  // 0.0 to 1.0, higher is more similar
)
```

---

## Operations

### CRUD Operations

The fragments from here to the end of the page use `store`, a `VectorStore` such as the one in the Quick Start,
`record` and `records` (a `VectorRecord` and a `Seq[VectorRecord]`), `ids` (a `Seq[String]`) and `embeddingVector`,
a query embedding (an `Array[Float]`).

```scala
// Single record operations
store.upsert(record)           // Insert or replace
store.get("doc-id")            // Retrieve by ID
store.delete("doc-id")         // Delete by ID

// Batch operations (more efficient)
store.upsertBatch(records)     // Insert/replace multiple
store.getBatch(ids)            // Retrieve multiple
store.deleteBatch(ids)         // Delete multiple

// Clear all records
store.clear()
```

### Search

```scala
// Basic search
val results = store.search(
  queryVector = embeddingVector,
  topK = 10
)

// Search with metadata filter
val filter = MetadataFilter.Equals("type", "document")
val filtered = store.search(
  queryVector = embeddingVector,
  topK = 10,
  filter = Some(filter)
)
```

### Listing and Pagination

```scala
// List all records
val all = store.list()

// Paginate results
val page1 = store.list(limit = 10, offset = 0)
val page2 = store.list(limit = 10, offset = 10)

// List with filter
val docs = store.list(filter = Some(MetadataFilter.Equals("type", "doc")))
```

### Statistics

```scala
val stats = store.stats()

stats.foreach { s =>
  println(s"Total records: ${s.totalRecords}")
  println(s"Dimensions: ${s.dimensions}")
  println(s"Size: ${s.formattedSize}")
}
```

---

## Metadata Filtering

The `MetadataFilter` DSL allows composing complex filters:

### Basic Filters

```scala
import org.llm4s.vectorstore.MetadataFilter._

// Exact match
val byType = Equals("type", "document")

// Contains substring
val byContent = Contains("summary", "Scala")

// Has key (any value)
val hasAuthor = HasKey("author")

// Value in set
val byLang = In("lang", Set("en", "es", "fr"))
```

### Combining Filters

```scala
// AND - both conditions must match
val andFilter = Equals("type", "doc").and(Equals("lang", "en"))

// OR - either condition can match
val orFilter = Equals("type", "doc").or(Equals("type", "article"))

// NOT - negate a filter
val notFilter = !Equals("archived", "true")

// Complex combinations
val complex = Equals("type", "doc")
  .and(Equals("lang", "en").or(Equals("lang", "es")))
  .and(!Equals("draft", "true"))
```

The SQLite and PostgreSQL stores and keyword indexes all give the same answers. `Contains` is a literal,
case-sensitive substring test, so `%` and `_` are ordinary characters. `Not` keeps a record that lacks the key, so
`!Equals("draft", "true")` matches a record with no `draft` key. An empty `In` matches nothing. A key is matched as
written, so a key holding `.`, a space, `:` or `/` names itself rather than a JSON path.

### Number ranges

`Gt`, `Gte`, `Lt` and `Lte` compare a metadata value as a number, since every metadata value is stored as text:

```scala
import org.llm4s.vectorstore.MetadataFilter
import org.llm4s.vectorstore.MetadataFilter._

val important = Gte("priority", 3)
val inRange   = MetadataFilter.between("priority", 1, 5)   // both ends included
val cheap     = Lt("price", 9.99)
```

A value is a number when it is an optional minus sign and digits with at most one decimal point, in at most 300
characters (`10`, `-2.5`, `.5`). `+1`, `1e3`, `1,000`, a space, `abc` or a longer text are not numbers. A value that is not a number is treated like a missing key:
no range filter selects it, and `!Gt("priority", 3)` keeps it. Numbers are compared as doubles, and a bound that is
NaN or infinite matches nothing.

The SQLite and PostgreSQL stores and keyword indexes run range filters. Qdrant, Elasticsearch, OpenSearch and Redis
do not yet: they refuse the filter with a `ValidationError`, and never run it without the condition.

### Exact integers

`Gt` and the others compare doubles, so they cannot tell some integers beyond 2^53 (about 9 × 10^15) apart.
`CompareInteger` compares every `Long` exactly. Use it for large ids, counters and revisions:

```scala
import org.llm4s.vectorstore.MetadataFilter._

val newer   = CompareInteger("revision", Comparison.Gt, 9007199254740992L)
val inBatch = CompareInteger("id", Comparison.Gte, 1000L).and(CompareInteger("id", Comparison.Lt, 2000L))
```

A value is an integer when it is digits, with an optional minus sign, that fit in a `Long`: `42`, `-7`, and `007`, which
is 7. `7.0`, `+7`, `1e3`, `1,000`, a number too large for a `Long` and other text are not. They are treated like a missing
key: no integer filter selects them, and `!CompareInteger("revision", Comparison.Gt, 5L)` keeps them.

The SQLite and PostgreSQL stores and keyword indexes and `PgSearchIndex` run integer filters, on every PostgreSQL
version the stores support. Qdrant, Elasticsearch, OpenSearch and Redis refuse them with a `ValidationError`.

### Times

`after`, `before` and `between` compare a metadata value as a time. `CompareTime` is the full form, with any of the
four operators:

```scala
import org.llm4s.vectorstore.MetadataFilter
import org.llm4s.vectorstore.MetadataFilter._

import java.time.Instant

val start = Instant.parse("2026-01-01T00:00:00Z")
val end   = Instant.parse("2026-03-31T23:59:59.999Z")

val changedSince = CompareTime("lastModified", Comparison.Gte, start)
val olderThan    = before("lastModified", start)
val firstQuarter = MetadataFilter.between("lastModified", start, end)   // both ends included
```

A value is a time in either of two forms. One store can hold both, and no schema is needed:

| Stored text | Read as |
|---|---|
| Digits, with an optional minus sign: `1767225600000` | Epoch milliseconds, any number that fits in a `Long` |
| UTC ISO-8601: `2026-01-01T00:00:00Z` | A date and time with seconds, up to nine decimals, and `Z` or `+00:00` |

- **Epoch seconds are not supported.** They are digits too, so they are read as milliseconds: `1767225600` is a day in
  January 1970. Store milliseconds.
- **Anything else is treated like a missing key:** another time zone or none, a date without a time, a date that does
  not exist such as `2026-02-30T00:00:00Z`, or other text. No time filter selects it, and
  `!after("lastModified", start)` keeps it.
- **Times are compared in whole milliseconds.** Finer decimals, stored or in the bound, are cut off.
- `FileLoader`, `UrlLoader`, `S3Loader` and `WebCrawlerLoader` store `lastModified` in epoch milliseconds, when the
  source gives a date.

The SQLite stores and keyword indexes run time filters, and so do the PostgreSQL ones and `PgSearchIndex` on
PostgreSQL 16 or later. An older PostgreSQL server, Qdrant, Elasticsearch, OpenSearch and Redis refuse them with a
`ValidationError`. No index serves a time filter: every record the rest of the query leaves is read, so on a large
store combine it with a selective filter.

### Lists

Metadata values are text, so a list is stored as a JSON array: `"tags" -> """["scala","python"]"""`. `ContainsAny` finds
the records whose list holds at least one of the values, and `ContainsAll` those whose list holds every one:

```scala
import org.llm4s.vectorstore.MetadataFilter._

val jvm  = ContainsAny("tags", Set("scala", "java"))
val both = ContainsAll("tags", Set("scala", "python"))
```

- **Elements are compared whole, and case-sensitively.** `Contains("tags", "java")` looks for text, so it also finds
  `["javascript"]`; `ContainsAny("tags", Set("java"))` does not.
- **Only strings count.** A number, `true`, `null`, an object or a list inside the array is not an element.
- **An empty `ContainsAny` selects nothing.** An empty `ContainsAll` selects every record whose value is a list.
- **Any other value is treated like a missing key:** text such as `scala,python`, broken JSON, or an array with more than
  500 `[` and `{` in it or longer than 10,000,000 characters. No list filter selects it, and
  `!ContainsAny("tags", Set("scala"))` keeps it.
- **So a negated list filter deletes those records too.** `store.deleteByFilter(!ContainsAny("tags", Set("scala")))`
  deletes every record that `Not` keeps. That includes one without `tags`, one whose value is not a list, and one whose
  array is over a limit, even if that array holds `"scala"`.
- PostgreSQL's `jsonb` cannot hold `\u0000`, half of a surrogate pair or a number like `1e999999`. An array with one of
  those is not a list there, but it is on SQLite.

The SQLite stores and keyword indexes run list filters, and so do the PostgreSQL ones and `PgSearchIndex` on
PostgreSQL 16 or later. An older PostgreSQL server, Qdrant, Elasticsearch, OpenSearch and Redis refuse them with a
`ValidationError`. No index serves a list filter, so combine it with a selective one on a large store.

### Declaring fields

A filter on a misspelt key, or with the wrong operator, is not an error: it finds nothing. To catch such mistakes, for
example in a filter from a user or a model, declare the fields and validate each filter before the search:

```scala
import org.llm4s.vectorstore.{ MetadataField, MetadataFilter, MetadataSchema }

val schema = MetadataSchema(
  MetadataField.time("lastModified", "When the source last changed"),
  MetadataField.integer("priority"),
  MetadataField.textList("tags", allowed = Some(Set("scala", "python")))
)

val checked = schema.validate(MetadataFilter.Contains("tags", "java"))
// Left: 'tags' holds a list of text, so Contains does not apply; use ContainsAny, ContainsAll or HasKey
```

A valid filter comes back unchanged. Otherwise the `ValidationError` lists every mistake with the valid choices: an
unknown field, an operator that the field's type does not take, or a value that is not allowed.

| Field | Operators, besides `HasKey` |
|---|---|
| `MetadataField.text` | `Equals`, `In`, `Contains` |
| `MetadataField.number` | `Gt`, `Gte`, `Lt`, `Lte` |
| `MetadataField.integer` | `CompareInteger` |
| `MetadataField.time` | `CompareTime`, so `after` and `before` too |
| `MetadataField.textList` | `ContainsAny`, `ContainsAll` |

- **A number is not compared as text.** `Equals("priority", "7")` would miss a stored `007`, so an integer or number
  field refuses `Equals` and `In`. For an exact match, join two comparisons with `and`: `Gte` and `Lte` on a number
  field, or `CompareInteger` with `Comparison.Gte` and with `Comparison.Lte` on an integer field.
- **On a store that refuses `CompareInteger`,** such as Qdrant, declare the field as `text`. `Equals` and `In` then work
  on it, and match the text exactly as it is stored.
- **`allowed`** limits the values of `Equals`, `In`, `ContainsAny` and `ContainsAll`. `Contains` takes any text.
  `None`, the default, allows any value, and `Some(Set.empty)` allows none. So a list of values that your application
  loads, and that comes back empty, refuses every value. A filter that names no value, such as `HasKey("tags")` or
  `ContainsAny("tags", Set.empty)`, is still valid.
- **Declare each name once.** With a name declared twice, `validate` refuses every filter. Call
  `schema.validate(MetadataFilter.All)` at startup, and the mistake shows before the first real filter.
- **`withFilterable(false)`** declares a field that no filter may use.
- **The schema is optional, and checks filters only.** No store reads it, and stored records are not checked. It says
  nothing about what a store can run: Qdrant still refuses a valid `CompareInteger`.

### Using Filters

With `byType` and `complex` from the filters above:

```scala
// In search
store.search(embeddingVector, topK = 10, filter = Some(byType))

// In list
store.list(filter = Some(complex))

// In count
store.count(filter = Some(byType))

// Delete by filter
store.deleteByFilter(Equals("archived", "true"))
```

---

## Factory Configuration

### Using VectorStoreFactory

`VectorStoreFactory` covers the backends inside `llm4s-rag` (SQLite, pgvector, Qdrant). A backend in a module of its
own, such as [Chroma](vector-store-chroma), [Elasticsearch](vector-store-elasticsearch), [OpenSearch](vector-store-opensearch) or [Redis](vector-store-redis), is built with its own constructor, and any `VectorStore` can be passed
wherever one is taken.

```scala
import org.llm4s.vectorstore._

// In-memory (default)
val memStore = VectorStoreFactory.inMemory()

// File-based SQLite
val fileStore = VectorStoreFactory.sqlite("/path/to/db.sqlite")

// From provider name
val store = VectorStoreFactory.create("sqlite", path = Some("/path/to/db.sqlite"))

// From config object
val config = VectorStoreFactory.Config.sqlite("/path/to/db.sqlite")
val configStore = VectorStoreFactory.create(config)
```

### Configuration Options

```scala
import org.llm4s.security.Secret
// Default in-memory config
val defaultConfig = VectorStoreFactory.Config.default

// SQLite file config
val sqliteConfig = VectorStoreFactory.Config.sqlite("/path/to/vectors.db")

// In-memory config
val memConfig = VectorStoreFactory.Config.inMemory

// pgvector config
val pgConfig = VectorStoreFactory.Config.pgvector(
  connectionString = "jdbc:postgresql://localhost:5432/postgres",
  tableName = "vectors"
)

// Qdrant config
val qdrantConfig = VectorStoreFactory.Config.qdrant(
  collectionName = "vectors",
  port = 6333
)

// Qdrant Cloud config
val qdrantCloudConfig = VectorStoreFactory.Config.qdrantCloud(
  cloudUrl = "https://xxx.qdrant.io",
  apiKey = Secret("your-api-key"),
  collectionName = "vectors"
)

// With options
val withOptions = VectorStoreFactory.Config()
  .withSQLite("/path/to/db.sqlite")
  .withOption("cache_size", "10000")
```

---

## Hybrid Search

Hybrid search combines vector similarity with BM25 keyword search, fused by reciprocal rank or by weighted
scores, with PostgreSQL's native full-text search as one keyword backend: [Hybrid Search](hybrid-search).

Moved: <a id="quick-start-1"></a>[Quick Start](hybrid-search#quick-start), <a id="fusion-strategies"></a>[Fusion Strategies](hybrid-search#fusion-strategies), <a id="keyword-search-in-other-languages"></a>[Keyword search in other languages](hybrid-search#keyword-search-in-other-languages), <a id="how-weightedscore-combines-the-two-channels"></a>[How WeightedScore combines the two channels](hybrid-search#how-weightedscore-combines-the-two-channels), <a id="invalid-weights"></a>[Invalid weights](hybrid-search#invalid-weights), <a id="bm25-keyword-index"></a>[BM25 Keyword Index](hybrid-search#bm25-keyword-index), <a id="factory-methods"></a>[Factory Methods](hybrid-search#factory-methods), <a id="postgresql-native-hybrid-search"></a>[PostgreSQL Native Hybrid Search](hybrid-search#postgresql-native-hybrid-search).

---

## Reranking

A reranker reorders the hits of a search by relevance to the query, with Cohere's API or an LLM:
[Reranking](reranking).

Moved: <a id="quick-start-2"></a>[Quick Start](reranking#quick-start), <a id="reranker-options"></a>[Reranker Options](reranking#reranker-options), <a id="llm-reranker"></a>[LLM Reranker](reranking#llm-reranker), <a id="reranking-in-the-rag-pipeline"></a>[Reranking in the RAG pipeline](reranking#reranking-in-the-rag-pipeline), <a id="direct-reranking-api"></a>[Direct Reranking API](reranking#direct-reranking-api), <a id="configuration"></a>[Configuration](reranking#configuration).

---

## Non-blocking pgvector with Skunk

`llm4s-vectorstore-skunk` (experimental) is a pgvector store over [Skunk](https://typelevel.org/skunk/), for applications that have no JDBC pool. It uses the same table as `PgVectorStore`, so each reads what the other wrote.

The module builds against Skunk 1.0.0 (cats-effect 3.7 and fs2 3.13), not Skunk 0.6. It uses your application's
Skunk session pool, with otel4s tracing and metrics instead of natchez. It does not require the separate
`llm4s-effect` adapter module.

```sbt
libraryDependencies += "org.llm4s" %% "llm4s-vectorstore-skunk" % llm4sVersion
```

```scala
import cats.effect.IO
import org.llm4s.vectorstore.skunk.SkunkVectorStore
import org.typelevel.otel4s.metrics.Meter
import org.typelevel.otel4s.trace.Tracer
import skunk.{ RedactionStrategy, Session }

def pool(dbPassword: String) = {
  given Meter[IO]  = Meter.noop[IO]
  given Tracer[IO] = Tracer.noop[IO]
  Session
    .Builder[IO]
    .withHost("localhost")
    .withUserAndPassword("postgres", dbPassword)
    .withDatabase("postgres")
    .withRedactionStrategy(RedactionStrategy.All)
    .pooled(10)
}

def run(dbPassword: String, queryVector: Array[Float]) =
  pool(dbPassword).use { sessions =>
    SkunkVectorStore.create(sessions, "vectors").flatMap {
      case Left(error)  => IO.println(error.message)
      case Right(store) => store.search(queryVector, 5, None).flatMap(IO.println)
    }
  }
```

Every operation returns `IO[Result[A]]`. Your application owns the session pool and closes it. `store.blocking` gives a `VectorStore` for code that takes one. The store does not build HNSW indexes: create them with `PgVectorStore.createHnswIndex`, or in SQL.

The pool in this example redacts bound values from Skunk's diagnostics and tracing; keep that setting when enabling
real tracing if queries carry private content. The store itself returns short errors without attaching the database
exception and its full diagnostic.

Skunk supports at most 32,767 parameters per statement. A large `In` filter uses a parameter per value, plus one for
the key and any other parameters in the operation. Varying the number of values also produces different SQL statements;
for workloads with many different filter shapes, consider the lifetime and cache settings of the caller-owned session
pool. Initialise the table before starting multiple application instances, as with `PgVectorStore`.

## Document Chunking

Chunking strategies, presets, source metadata and the validated settings that split documents before they are
embedded: [Document Chunking](document-chunking).

Moved: <a id="quick-start-3"></a>[Quick Start](document-chunking#quick-start), <a id="chunking-strategies"></a>[Chunking Strategies](document-chunking#chunking-strategies), <a id="configuration-presets"></a>[Configuration Presets](document-chunking#configuration-presets), <a id="with-source-metadata"></a>[With Source Metadata](document-chunking#with-source-metadata), <a id="chunk-metadata"></a>[Chunk Metadata](document-chunking#chunk-metadata), <a id="invalid-chunking-settings"></a>[Invalid Chunking Settings](document-chunking#invalid-chunking-settings), <a id="chunking-best-practices"></a>[Chunking Best Practices](document-chunking#chunking-best-practices).

---

## In an application

- [Vector Stores in the RAG Pipeline](vector-store-rag): a store behind the RAG pipeline, a complete example and
  measuring the answers' quality.
- [Vector Store Best Practices](vector-store-practices): resources, batches, errors, metadata, the contract suites
  and each backend's performance.

Moved: <a id="integration-with-rag-pipeline"></a>[Integration with RAG Pipeline](vector-store-rag#integration-with-rag-pipeline), <a id="complete-rag-example"></a>[Complete RAG Example](vector-store-rag#complete-rag-example), <a id="best-practices"></a>[Best Practices](vector-store-practices#best-practices), <a id="resource-management"></a>[Resource Management](vector-store-practices#resource-management), <a id="batch-operations"></a>[Batch Operations](vector-store-practices#batch-operations), <a id="error-handling"></a>[Error Handling](vector-store-practices#error-handling), <a id="metadata-design"></a>[Metadata Design](vector-store-practices#metadata-design), <a id="testing-a-store-with-the-contract-suites"></a>[Testing a store with the contract suites](vector-store-practices#testing-a-store-with-the-contract-suites), <a id="performance-considerations"></a>[Performance Considerations](vector-store-practices#performance-considerations), <a id="sqlite-backend"></a>[SQLite Backend](vector-store-practices#sqlite-backend), <a id="pgvector-backend"></a>[pgvector Backend](vector-store-practices#pgvector-backend), <a id="qdrant-backend"></a>[Qdrant Backend](vector-store-practices#qdrant-backend), <a id="choosing-a-backend"></a>[Choosing a Backend](vector-store-practices#choosing-a-backend).

---

## API Reference

### VectorStore Trait

```scala
trait VectorStore {
  def upsert(record: VectorRecord): Result[Unit]
  def upsertBatch(records: Seq[VectorRecord]): Result[Unit]
  def search(queryVector: Array[Float], topK: Int = 10,
             filter: Option[MetadataFilter] = None): Result[Seq[ScoredRecord]]
  def get(id: String): Result[Option[VectorRecord]]
  def getBatch(ids: Seq[String]): Result[Seq[VectorRecord]]
  def delete(id: String): Result[Unit]
  def deleteBatch(ids: Seq[String]): Result[Unit]
  def deleteByPrefix(prefix: String): Result[Long]
  def deleteByFilter(filter: MetadataFilter): Result[Long]
  def count(filter: Option[MetadataFilter] = None): Result[Long]
  def list(limit: Int = 100, offset: Int = 0,
           filter: Option[MetadataFilter] = None): Result[Seq[VectorRecord]]
  def clear(): Result[Unit]
  def stats(): Result[VectorStoreStats]
  def close(): Unit
}
```

---

Moved: <a id="measuring-rag-quality"></a>[Measuring RAG Quality](vector-store-rag#measuring-rag-quality), <a id="quick-evaluation"></a>[Quick Evaluation](vector-store-rag#quick-evaluation), <a id="benchmarking-different-configurations"></a>[Benchmarking Different Configurations](vector-store-rag#benchmarking-different-configurations).

---

## Next Steps

- **[RAG Evaluation Guide](rag-evaluation)** - Measure and improve RAG quality
- **[Embeddings Configuration](../getting-started/configuration#embeddings-configuration)** - Configure embedding providers
- **[Examples Gallery](/examples/#embeddings)** - See RAG examples in action
- **[RAG in a Box](https://github.com/llm4s/rag_in_a_box)** - Production-ready RAG server with REST API, admin UI, and deployment options
