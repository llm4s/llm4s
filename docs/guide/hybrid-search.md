---
layout: page
title: Hybrid Search
description: "Hybrid search in LLM4S: vector and BM25 keyword search fused by RRF or weighted scores, keyword search in other languages, and PostgreSQL native search."
search_title: "Hybrid vector and BM25 search in Scala"
nav_order: 7
parent: Vector Store
grand_parent: RAG and Data
type: guide
module: llm4s-rag
---

# Hybrid Search
{: .no_toc }

Combine vector similarity with keyword search, and choose how the two are fused.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

Hybrid search combines vector similarity (semantic) with BM25 keyword matching for better retrieval quality. LLM4S provides a `HybridSearcher` that fuses results from both search types.

## Quick Start

```scala
import org.llm4s.vectorstore._

val embedding = Array(0.1f, 0.2f, 0.3f)

val results = for {
  // Create stores
  vectorStore  <- VectorStoreFactory.inMemory()
  keywordIndex <- KeywordIndex.inMemory()

  // Create hybrid searcher
  searcher = HybridSearcher(vectorStore, keywordIndex)

  // Index documents in both stores
  _ <- vectorStore.upsert(VectorRecord("doc-1", embedding, Some("Scala programming language")))
  _ <- keywordIndex.index(KeywordDocument("doc-1", "Scala programming language"))

  // Search with both vector and keyword
  found <- searcher.search(
    queryEmbedding = embedding,
    queryText = "Scala",
    topK = 10
  )
  _ = searcher.close()
} yield found

results.foreach(_.foreach { r =>
  println(s"${r.id}: ${r.score} (vector: ${r.vectorScore}, keyword: ${r.keywordScore})")
})
```

## Fusion Strategies

Choose how to combine vector and keyword scores, given a `searcher: HybridSearcher` and a query `embedding` as in
the Quick Start:

```scala
import org.llm4s.vectorstore.FusionStrategy._

// Reciprocal Rank Fusion (default) - rank-based, robust to score differences
val rrfResults = searcher.search(embedding, "query", strategy = RRF(k = 60))

// Weighted Score - normalized scores with configurable weights
val weightedResults = searcher.search(
  embedding, "query",
  strategy = WeightedScore(vectorWeight = 0.7, keywordWeight = 0.3)
)

// Single-mode search
val vectorOnly = searcher.search(embedding, "query", strategy = VectorOnly)
val keywordOnly = searcher.search(embedding, "query", strategy = KeywordOnly)
```

`RRF`'s `k` must be 0 or more, and `k = 0` scores each hit `1 / rank`: a negative `k` throws `IllegalArgumentException`,
as invalid `WeightedScore` weights do.

**When to use each strategy:**

| Strategy | Best For |
|----------|----------|
| RRF (default) | General use, heterogeneous sources |
| WeightedScore | When you know relative importance |
| VectorOnly | Semantic/conceptual queries |
| KeywordOnly | Exact term matching, names, codes |

A keyword query is free text, not query syntax. On the SQLite index every word is an optional term: a chunk need not
hold all of them, and BM25 ranks those that hold more of them first, so a question such as "what is the capital of
France" still finds a chunk about Paris. A balanced `"..."` is a phrase, a trailing `*` makes a word a prefix, and
anything else (quotes left open, `NOT`, `:`, `^`, parentheses) is searched as text. A blank query finds nothing.
PostgreSQL requires every word unless you
[ask for any or some of them](#which-chunks-a-postgresql-keyword-query-finds), which suits questions asked in full.

### Keyword search in other languages

Both keyword indexes split text into words at spaces and punctuation by default, so a run of Chinese, Japanese or
Thai text is one word and a query for a word inside it finds nothing. Choose how text is split when the index is
created; it is fixed from then on, and opening the index with another choice is a `Left` naming both:

- **SQLite**: `SQLiteKeywordIndex.Tokenizer.Trigram` finds any substring of three or more characters, in any script.
  It has no stemming, a query word shorter than three characters matches nothing, and the index is about three
  times the size of the text.
- **PostgreSQL**: the `language` is a text search configuration. Besides the built-in ones (`english`, `german`,
  `simple`, ...) it takes the name of a custom configuration, schema-qualified or not, such as one on the
  [zhparser](https://github.com/amutu/zhparser) parser for Chinese. PostgreSQL's own parser does not segment CJK
  text under any configuration.

```scala
import org.llm4s.security.Secret
import org.llm4s.vectorstore._

val cjk      = SQLiteKeywordIndex("keywords.db", tokenizer = SQLiteKeywordIndex.Tokenizer.Trigram)
val chinese  = PgKeywordIndex(PgKeywordIndex.Config.local("documents").withLanguage("zhcfg"))
val searcher = HybridSearcher.pgvectorShared(
  "jdbc:postgresql://localhost:5432/rag",
  password = Secret("secret"),
  language = "german"
)
```

PostgreSQL keeps only the first 63 bytes of a name, so an index name such as `idx_<table>_metadata` that would be
longer is shortened, with a hash of the table name in it: a table of any valid name keeps all of its indexes.

### When one leg fails

If one leg of an RRF or weighted search fails, the searcher answers from the other and logs a WARN.
`HybridSearcher.withLegFailurePolicy(LegFailurePolicy.Fail)` (or `RAGConfig.withLegFailurePolicy`) fails the search
instead.

A filter that a store cannot run is not such a failure: under either policy the search returns the store's error, also
when the other leg fails for another reason. Trying again does not help, and an answer from one leg would hide it. For
example, a range filter with a Qdrant store and a SQLite keyword index returns Qdrant's `ValidationError`.

A `VectorStore`, `KeywordIndex` or `SearchIndex` of your own gets the same behaviour when it refuses a filter with a
`ValidationError` on the field `filter`: `Left(ValidationError("filter", "this store does not compare numbers"))`. Any
other error, such as a `ValidationError` on another field, follows the policy.

### How WeightedScore combines the two channels

Vector similarity and keyword scores live on different scales, so each channel is brought to `[0, 1]` on its own. A
vector score is already on one scale on every store, `(1 + cos) / 2`, and is kept as it is: a weak match stays weak.
A keyword score (BM25 on SQLite, `ts_rank_cd` or a BM25-like score on Postgres) has no fixed scale, so it is saturated against the channel's
median hit, `s / (s + median)`: a hit at the median scores `0.5`, better ones approach `1.0`. A channel's only hit, or
hits that all tie, score `0.5`, so one marginal keyword hit does not count as much as a perfect match. A chunk the
channel did not return at all scores `0.0` for that channel, and any genuine hit scores above it. The final score is
the weighted average of the two channel scores, so it lies in `[0, 1]`. Equal scores are ordered by the best rank the
chunk had in either channel, then by id.

```scala
import org.llm4s.vectorstore._

// Only the vector channel counts (vector weight 1.0), and the keyword channel finds nothing.
val hits = for {
  store    <- VectorStoreFactory.inMemory()
  keywords <- KeywordIndex.inMemory()
  _        <- store.upsert(VectorRecord("strong", Array(1f, 0f), Some("strong")))
  _        <- store.upsert(VectorRecord("weak", Array(0.6f, 0.8f), Some("weak")))
  found <- HybridSearcher(store, keywords).search(
    Array(1f, 0f),
    "no keyword matches this",
    topK = 5,
    strategy = FusionStrategy.WeightedScore(vectorWeight = 1.0, keywordWeight = 0.0)
  )
} yield found.map(hit => hit.id -> hit.score)
// Right(Seq("strong" -> 1.0, "weak" -> 0.8)): cosine 0.6 is (1 + 0.6) / 2 on every store
```

### Invalid weights

`WeightedScore` needs finite, non-negative weights that are not both zero and whose sum is finite. Anything else
(`WeightedScore(0.0, 0.0)`, a negative, `NaN` or infinite weight) throws `IllegalArgumentException` from the
constructor, as does `RAGConfig.withWeightedScore`, which builds one. That is deliberate: weights written in code are
a programming error, like any `require`-guarded case class, and the chainable `RAGConfig` builders return a
`RAGConfig`, so they cannot return a `Left`.

If the weights come from user input, check them first so a bad value becomes a `Left` instead of an exception.
Letting the constructor do the checking keeps the rules in one place:

```scala
import org.llm4s.syntax.toResult
import org.llm4s.types.Result
import org.llm4s.vectorstore.FusionStrategy
import scala.util.Try

def weightedScore(vector: Double, keyword: Double): Result[FusionStrategy] =
  Try(FusionStrategy.WeightedScore(vector, keyword)).toResult
```

## BM25 Keyword Index

The `KeywordIndex` provides BM25-scored full-text search using SQLite FTS5:

```scala
import org.llm4s.vectorstore._

val results = for {
  // Create keyword index
  index <- KeywordIndex.inMemory()

  // Index documents
  _ <- index.index(KeywordDocument("doc-1", "Scala is a programming language"))
  _ <- index.index(KeywordDocument("doc-2", "Python is also popular"))

  // Search with highlights
  found <- index.searchWithHighlights("programming", topK = 5)
  _ = index.close()
} yield found

results.foreach(_.foreach { r =>
  println(s"${r.id}: ${r.score}")
  r.highlights.foreach(h => println(s"  ...${h}..."))
})
```

## Factory Methods

Each returns a `Result[HybridSearcher]`:

```scala
import org.llm4s.vectorstore._

// In-memory (development)
val memSearcher = HybridSearcher.inMemory()

// File-based SQLite
val fileSearcher = HybridSearcher.sqlite(
  vectorDbPath = "/path/to/vectors.db",
  keywordDbPath = "/path/to/keywords.db"
)

// From configuration
val config = HybridSearcher.Config()
  .withVectorStore(
    VectorStoreFactory.Config.pgvector(
      connectionString = "jdbc:postgresql://localhost:5432/mydb",
      tableName = "vectors"
    )
  )
  .withRRF(k = 60)

val configSearcher = HybridSearcher(config)
```

## PostgreSQL Native Hybrid Search

For production deployments, you can run fully PostgreSQL-based hybrid search using pgvector for vector similarity and PostgreSQL native full-text search (tsvector/tsquery) for BM25-like keyword matching. This eliminates the need for a separate SQLite database.

**Requirements:** PostgreSQL 16+ with pgvector extension (PostgreSQL 18+ recommended for best performance)

```scala
import org.llm4s.security.Secret
import org.llm4s.vectorstore._

val embedding = Array(0.1f, 0.2f, 0.3f)

val results = for {
  // Create fully PostgreSQL-based hybrid searcher with shared connection pool
  searcher <- HybridSearcher.pgvectorShared(
    connectionString = "jdbc:postgresql://localhost:5432/mydb",
    user = "postgres",
    password = Secret("secret"),
    vectorTableName = "vectors",
    keywordTableName = "documents"
  )

  // Index documents (both vector and keyword stores share the same PostgreSQL database)
  _ <- searcher.vectorStore.upsert(VectorRecord("doc-1", embedding, Some("Scala programming")))
  _ <- searcher.keywordIndex.index(KeywordDocument("doc-1", "Scala programming"))

  // Search using both vector similarity and PostgreSQL full-text search
  found <- searcher.search(embedding, "Scala", topK = 10)
  _ = searcher.close()
} yield found
```

**PostgreSQL Keyword Index:**

The `PgKeywordIndex` uses PostgreSQL native full-text search capabilities:
- **tsvector** for tokenized document representation
- **ts_rank_cd** for relevance scoring, or [BM25-like ranking](#which-chunks-a-postgresql-keyword-query-finds) when a chunk need not hold every word
- **websearch_to_tsquery** for natural search syntax (supports `"exact phrases"`, `OR`, `-exclude`)
- **ts_headline** for highlighted snippets
- **GIN indexes** for fast full-text and metadata queries

```scala
import org.llm4s.security.Secret
import org.llm4s.vectorstore._

val filtered = for {
  // Create standalone PostgreSQL keyword index
  keywordIndex <- KeywordIndex.postgres(
    connectionString = "jdbc:postgresql://localhost:5432/mydb",
    user = "postgres",
    password = Secret("secret"),
    tableName = "documents"  // Creates documents_keyword table
  )

  // Index with metadata
  _ <- keywordIndex.index(KeywordDocument(
    id = "doc-1",
    content = "PostgreSQL provides powerful full-text search",
    metadata = Map("lang" -> "en", "type" -> "tutorial")
  ))

  // Search with highlights
  highlighted <- keywordIndex.searchWithHighlights("full-text search", topK = 5)
  _ = highlighted.foreach { r =>
    println(s"${r.id}: ${r.score}")
    r.highlights.foreach(h => println(s"  ${h}"))  // Contains <b>highlighted</b> terms
  }

  // Filter by metadata
  found <- keywordIndex.search(
    "PostgreSQL",
    topK = 10,
    filter = Some(MetadataFilter.Equals("lang", "en"))
  )
  _ = keywordIndex.close()
} yield found
```

### Which chunks a PostgreSQL keyword query finds

By default a chunk must hold every word of the query. That suits a few chosen words, but a question asked in full often
finds nothing, and hybrid search is then vector search alone. `PgKeywordSearchOptions` changes it, for `PgKeywordIndex`
and `PgSearchIndex.keywordQuery`. The options are read by each search and stored nowhere, so changing them needs no new
index and no indexing again.

| `withMatching` | A chunk is found when it holds | Ranked by |
|---|---|---|
| `KeywordMatch.AllTerms` (default) | every word and `"phrase"` of the query, unless it says `or` | PostgreSQL's `ts_rank_cd` |
| `KeywordMatch.AnyTerm` | at least one of them | the terms it holds, a rare one counting more than a common one |
| `KeywordMatch.AtLeast(n)` | at least `n` of them, or all when the query has fewer | the same |

Stop words never count, and a word or phrase after a `-` leaves out the chunks that hold it, in every mode. For the last
two:

- `withMaxCandidates` (default 2,000) is the most chunks one search ranks, so that its time does not grow with the
  table. The query's rarest words choose them, and the common ones do only when those find fewer than `topK`. When a
  query of common words alone matches more, the best of the first `maxCandidates` found are returned.
- `withLengthNormalization` (default 0.75) is how much a long chunk's score is lowered, from 0 to 1.

```scala
import org.llm4s.security.Secret
import org.llm4s.vectorstore._

val options = PgKeywordSearchOptions()
  .withMatching(KeywordMatch.AnyTerm)
  .withMaxCandidates(10000)

val anyWord = PgKeywordIndex(
  PgKeywordIndex.Config
    .fromJdbc("jdbc:postgresql://localhost:5432/mydb", "postgres", Secret("secret"))
    .withSearchOptions(options)
)
```

For `PgSearchIndex`, set `SearchIndex.PgConfig`'s `keywordSearch`, or pass it to `PgSearchIndex.fromDataSource`. For a
RAG pipeline, pass the index to `RAGConfig.withKeywordIndex`.

Which words are rare comes from the statistics `ANALYZE` collects, which autovacuum runs on its own soon after a bulk
load. Until a table has any, each search counts the words in its first 1,000 rows instead; run `ANALYZE <table>` after
a large first load to have the statistics at once.

PostgreSQL shows those statistics only to some roles. For `PgSearchIndex`, search as the role that owns the table, or as
a member of it: any other role never sees them, even after `ANALYZE`, and each of its searches counts the first 1,000
rows. The same happens to a role that row-level security applies to. Under `FORCE ROW LEVEL SECURITY` that includes the
owner for `PgKeywordIndex`, but not for `PgSearchIndex`, whose statistics belong to the index and not to the table. A
warning is logged, once per index, when the table has been analysed but its statistics cannot be read.

Measured on three public [BEIR](https://github.com/beir-cellar/beir) question sets, PostgreSQL 16, keyword search alone,
recall@10 with the share of questions that found nothing in brackets:

| Question set | `AllTerms` (default) | `AnyTerm` | SQLite |
|---|---|---|---|
| SciFact (5,183 documents, 300 questions) | 0.07 (91%) | 0.79 (0%) | 0.79 (0%) |
| NFCorpus (3,633 documents, 323 questions) | 0.09 (41%) | 0.15 (5%) | 0.15 (8%) |
| FiQA (57,638 documents, 200 of its questions) | 0.06 (66%) | 0.31 (0%) | 0.33 (0%) |

`AnyTerm` costs more: with `PgKeywordIndex`, a median of 10 to 50 ms a search on these sets, against 1 to 2 ms.

`PgSearchIndex` is slower, because it stores no parsed text and parses each candidate again. Median time of a search over
the same 8,000 made-up chunks of 350 words, `topK` 10:

| Query | `PgKeywordIndex`, `AnyTerm` | `PgSearchIndex`, `AllTerms` | `PgSearchIndex`, `AnyTerm` | the same, `withMaxCandidates(500)` |
|---|---|---|---|---|
| one rare and three common words | 9 ms | 26 ms | 60 ms | 58 ms |
| three words, each in about 9% of the chunks | 49 ms | 26 ms | 408 ms | 185 ms |
| three words that nearly every chunk holds | 43 ms | 2,367 ms | 1,140 ms | 322 ms |

With long chunks in `PgSearchIndex`, try a `withMaxCandidates` of about 500. Fewer candidates also means that good
chunks can be missed: of the ten results with the default 2,000, a limit of 500 kept 10, 8 and 2 for these three queries.

**RAG Configuration:**

Use `withPgHybrid()` to configure fully PostgreSQL-based hybrid search in the RAG pipeline:

```scala
import org.llm4s.security.Secret
import org.llm4s.config.Llm4sConfig
import org.llm4s.model.ModelRegistryService
import org.llm4s.rag._

val config = RAGConfig()
  .withEmbeddings("openai")
  .withPgHybrid(
    connectionString = "jdbc:postgresql://localhost:5432/mydb",
    user = "postgres",
    password = Secret("secret"),
    vectorTableName = "vectors",
    keywordTableName = "documents"
  )
  .withRRF(60)  // Reciprocal Rank Fusion

val results = for {
  registry <- Llm4sConfig.modelRegistryService()
  given ModelRegistryService = registry
  // The embedding provider's settings come from llm4s.embeddings
  rag <- RAG.build(config, _ => Llm4sConfig.embeddings())

  // Documents are stored in PostgreSQL for both vector and keyword search
  _     <- rag.ingestText("PostgreSQL hybrid search combines vector and full-text.", "doc-1")
  found <- rag.query("database search")
} yield found
```

**Benefits of PostgreSQL Native Hybrid:**
- Single database for all RAG storage (vectors, keywords, metadata)
- Shared connection pool for efficiency
- Native PostgreSQL transactions and ACID guarantees
- Simplified deployment and backup strategy
- Full-text search with stemming, stop words, and language support
