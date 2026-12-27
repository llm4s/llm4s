---
layout: page
title: PostgreSQL with pgvector
description: "Store LLM4S embeddings in PostgreSQL with pgvector: configuration, the table it creates, and sharing your application's connection pool."
search_title: "pgvector vector store for Scala RAG"
nav_order: 1
parent: Vector Store
grand_parent: RAG and Data
type: guide
module: llm4s-rag
---

# PostgreSQL with pgvector
{: .no_toc }

A vector store in PostgreSQL with the pgvector extension, on its own connections or on your application's pool.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

```scala
import org.llm4s.security.Secret
import org.llm4s.vectorstore._

// Local PostgreSQL with defaults
val store = VectorStoreFactory.pgvector().fold(
  e => throw new RuntimeException(s"Failed: ${e.formatted}"),
  identity
)

// Or with explicit connection settings (a Result, like every factory method)
val store2 = VectorStoreFactory.pgvector(
  connectionString = "jdbc:postgresql://localhost:5432/mydb",
  user = "postgres",
  password = Secret("secret"),
  tableName = "embeddings"
)

// Create HNSW indexes for faster search (optional): one per dimension the table holds; or
// createHnswIndex(dimensions = 1536, m = 16, efConstruction = 64) for one the table will hold
store.asInstanceOf[PgVectorStore].createHnswIndex()

store.close()
```

The `embedding` column takes vectors of any dimension, which pgvector cannot index as a whole, so `createHnswIndex`
builds a partial index on `(embedding::vector(n))` for each dimension `n`, and a search orders by that expression,
over the rows of its query's dimension only. A rebuild builds the new index before dropping the old one. A search
sets `hnsw.ef_search` to at least `topK` (pgvector's default, 40, would cap an indexed search at 40 rows).

A metadata filter is applied to the rows the HNSW index returns, nearest first, so how many of them pass depends on the
pgvector version (`SELECT extversion FROM pg_extension WHERE extname = 'vector'`):

- **0.8 or later:** each search turns on `hnsw.iterative_scan = relaxed_order`, and the scan goes on until `topK` rows
  pass the filter. It gives up after about `hnsw.max_scan_tuples` rows (20,000 by default) or
  `work_mem * hnsw.scan_mem_multiplier` of memory. So on a large table a search can still return fewer than `topK`
  records, or none, when very few records match, or when many match but too many others are nearer to the query. The
  result does not say that records are missing. Raising the limits finds more and takes longer:
  `ALTER DATABASE mydb SET hnsw.max_scan_tuples = 100000` applies to new connections.
- **Before 0.8:** the scan stops after `hnsw.ef_search` rows. A selective filter can return fewer than `topK` records, or
  none, even when enough records match.

PostgreSQL may also answer a search without the HNSW index. That search is exact, and neither limit applies.

Every store scores a search hit `(1 + cos) / 2`: identical vectors 1, orthogonal 0.5, opposite 0. A zero vector has
no direction and scores 0. On Elasticsearch's default quantised index an opposite vector scores 0.5 (see
[Elasticsearch](vector-store-elasticsearch)).

Every store's `list` returns records in insertion order, oldest first (a record written again counts from its latest
write), and pages that together hold every record once. `getBatch` and `deleteBatch` take any number of ids, and
`upsertBatch` any number of records: pgvector binds the ids as one array, and the HTTP stores send a large batch in
chunks (500 records, or 1,000 ids, per request). A permission index (`PgSearchIndex`) on a pgvector table builds the
same HNSW indexes with its own `createHnswIndex()`.

**Setup:** Requires PostgreSQL with pgvector extension:
```sql
CREATE EXTENSION IF NOT EXISTS vector;
```

## Sharing your application's connection pool

The factories above create a HikariCP pool and close it with the store. An application that already has a pool - a
doobie `HikariTransactor`, a Play or Slick pool, or a `javax.sql.DataSource` a platform team hands out with credential
rotation, metrics and TLS configured - can pass it instead. Every Postgres store and index takes a plain
`javax.sql.DataSource` that it **does not own**: closing the store leaves the pool open, and the pool's owner closes it.

| Store | Over a caller-owned `DataSource` |
| ----- | -------------------------------- |
| `PgVectorStore` | `PgVectorStore.create(dataSource, tableName)` or `PgVectorStore(dataSource, tableName)` |
| `PgKeywordIndex` | `PgKeywordIndex(dataSource, tableName)` or `PgKeywordIndex(dataSource, tableName, language)` |
| `HybridSearcher` | `HybridSearcher.pgvectorShared(dataSource, vectorTableName, keywordTableName)` (optionally a `FusionStrategy`) |
| `PgSearchIndex` | `PgSearchIndex.fromDataSource(dataSource, vectorTableName)` |
| `PostgresMemoryStore` | `PostgresMemoryStore.fromDataSource(dataSource, tableName, embeddingService)` |

With doobie, the transactor's `kernel` is the `HikariDataSource` behind it. Build the store inside the transactor's
`Resource`, so the pool outlives every store that borrows it:

```scala
import cats.effect.{ IO, Resource }
import doobie.hikari.HikariTransactor
import doobie.util.ExecutionContexts
import org.llm4s.vectorstore.{ PgVectorStore, VectorRecord }

// The application's pool. Its Resource closes it - no LLM4S store does.
val transactor: Resource[IO, HikariTransactor[IO]] =
  for {
    connectEc <- ExecutionContexts.fixedThreadPool[IO](16)
    xa <- HikariTransactor.newHikariTransactor[IO](
      "org.postgresql.Driver",
      "jdbc:postgresql://localhost:5432/mydb",
      "postgres",
      "secret",
      connectEc
    )
  } yield xa

// The store borrows `xa.kernel`; closing the store leaves the pool open.
val vectorStore: Resource[IO, PgVectorStore] =
  transactor.flatMap { xa =>
    Resource.make(
      IO.blocking(PgVectorStore.create(xa.kernel, "embeddings"))
        .flatMap(result => IO.fromEither(result.left.map(e => new RuntimeException(e.formatted))))
    )(store => IO.blocking(store.close()))
  }

// Store calls are blocking JDBC: run them on the blocking pool.
val program: IO[Long] =
  vectorStore.use { store =>
    IO.blocking {
      for {
        _     <- store.upsert(VectorRecord("doc-1", Array(0.1f, 0.2f, 0.3f), Some("Scala programming")))
        count <- store.count()
      } yield count
    }.flatMap(result => IO.fromEither(result.left.map(e => new RuntimeException(e.formatted))))
  }
```

Every store call is blocking JDBC. From cats-effect code run it with `IO.blocking` (or `Sync[F].blocking`), from ZIO
with `ZIO.attemptBlocking`, so it never occupies a compute thread. Any `DataSource` works, not only HikariCP's: pgjdbc's
`PGSimpleDataSource` opens a connection per call, which is fine for tests and scripts. Hikari stays an implementation
detail of the config-based factories, and no public signature names it.
