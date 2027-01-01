---
layout: page
title: Elasticsearch
description: "Use an Elasticsearch cluster you already run as an LLM4S vector store with dense_vector kNN search, from llm4s-vectorstore-elasticsearch."
search_title: "Elasticsearch vector store for Scala RAG"
nav_order: 3
parent: Vector Store
grand_parent: RAG and Data
type: guide
module: llm4s-vectorstore-elasticsearch
---

# Elasticsearch
{: .no_toc }

`dense_vector` kNN search in an Elasticsearch cluster you already run.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

`ElasticsearchVectorStore` keeps the vectors in one index of an Elasticsearch cluster, through the REST API and
`llm4s-core`'s HTTP client: no Elasticsearch client library is added. It lives in its own module (Experimental):

```scala
libraryDependencies += "org.llm4s" %% "llm4s-vectorstore-elasticsearch" % llm4sVersion
```

```scala
import org.llm4s.security.Secret
import org.llm4s.vectorstore.elasticsearch._

// Local single node with security off:
// docker run -p 9200:9200 -e discovery.type=single-node -e xpack.security.enabled=false \
//   docker.elastic.co/elasticsearch/elasticsearch:8.15.3
val local = ElasticsearchVectorStore.local(index = "my-vectors")

// A secured cluster: an API key (its `encoded` value) or a username and password
val encodedKey = "your-encoded-api-key" // from your secret store
val config = ElasticsearchConfig("https://es.example.com:9200")
  .withIndex("my-vectors")
  .withAuth(ElasticsearchAuth.ApiKey(Secret(encodedKey)))
  .withSimilarity(ElasticsearchSimilarity.Cosine) // or DotProduct, L2Norm, MaxInnerProduct
  .withDimensions(1536)                           // unset: the first record's size
val store = ElasticsearchVectorStore(config)
```

Or from configuration, at the app edge:

```hocon
llm4s.vectorstore.elasticsearch {
  baseUrl    = "https://es.example.com:9200"   # ELASTICSEARCH_URL; default http://localhost:9200
  index      = "my-vectors"                    # ELASTICSEARCH_INDEX; default llm4s-vectors
  apiKey     = ${?ELASTICSEARCH_API_KEY}       # or username / password (ELASTICSEARCH_USERNAME, _PASSWORD)
  similarity = cosine                          # cosine | dot_product | l2_norm | max_inner_product
  dimensions = 1536
  # numCandidates  = 100                       # kNN candidates per shard; default max(100, 10 * topK)
  # refreshOnWrite = true                      # writes wait for a refresh, so a search sees them at once
  # timeout        = 30 seconds
}
```

```scala
import org.llm4s.config.ElasticsearchVectorStoreConfigLoader

val store = for {
  config <- ElasticsearchVectorStoreConfigLoader.default()
  store  <- ElasticsearchVectorStore(config)
} yield store
```

How it maps onto Elasticsearch:

- **Index**: created on the first upsert when it does not exist, with a `dense_vector` field (`embedding`, indexed
  for kNN with the configured similarity and size), `content` as `text`, `id` as `keyword`, and `metadata` kept in
  `_source` as written but not indexed, beside two `keyword` arrays the filters use: `metadata_keys` and
  `metadata_entries` (each entry the key's length, `:`, the key and the value). So no metadata key is a field path,
  and a key may hold `.`. `clear()` deletes the index; the next upsert creates it again. Whether the index exists is
  asked on every write, so an index another process deleted is created again with the right mapping. Reads of an
  index that does not exist yet answer as an empty store. An index an earlier release created mapped metadata keys as
  fields: the store refuses it on a write or a filtered read, and it must be
  [reindexed](../reference/migration#vector-stores-agree-on-dotted-keys-list-order-and-large-batches-3167-3351-3025).
- **Writes**: `upsertBatch` sends `_bulk` requests of 500 records (`deleteBatch` and `getBatch` 1,000 ids), only
  the last waiting for a refresh, and the document `_id` is the record ID, so an upsert replaces. A failed request
  fails the call and leaves the ones before it written. A record whose size differs from the configured `dimensions`
  is refused before anything is sent; a record Elasticsearch rejects is reported with its ID and reason.
  `deleteByPrefix` and `deleteByFilter` are `_delete_by_query` and return the number deleted.
- **Search**: an approximate kNN search with the metadata filter inside the `knn` clause, so `topK` results come back
  when that many records match. Elasticsearch's `_score` is clamped to `[0, 1]`: it already lies there for `cosine`
  and `l2_norm` (and for `dot_product` over unit vectors), while `max_inner_product` can score above 1. The store
  leaves `index_options` to Elasticsearch, whose default since 8.14, `int8_hnsw`, quantises vectors: a vector pointing
  away from the query (cosine below 0) then scores 0.5, as an orthogonal one does, rather than down to 0. Hits with a
  non-negative cosine score and rank as on the other stores.
- **Filters**: `Equals` and `In` are `term` and `terms` queries on `metadata_entries`, `HasKey` a `term` query on
  `metadata_keys`, `Contains` a `wildcard` query behind the literal key (the substring matched literally), and
  `And`, `Or` and `Not` are `bool` queries. An entry over Lucene's 32,766-byte term limit is indexed as its SHA-256, so
  `Equals` and `In` still match a value that long, but `Contains` never does, and `Not(Contains(...))` always does, in
  `deleteByFilter` too; `HasKey` behaves the same for a key that long.
- **Errors**: a 401 or 403 is an `AuthenticationError`, a 429 a `RateLimitError`, any other failing status a
  `ServiceError` with the status and the redacted body; configured credentials are masked wherever a body echoes them.

Limits to know: `list` pages with `from` and `size`, so `offset + limit` cannot exceed the index's
`max_result_window` (10,000 by default); `Contains` is a `wildcard` query, which a cluster with
`search.allow_expensive_queries: false` refuses. The base URL must be `https` when credentials are configured, unless the
host is loopback. `ElasticsearchVectorStoreSpec` in `modules/it` (`@Docker` tier, `ELASTICSEARCH_TEST_URL`) runs every
operation against a real cluster.

## Keyword search for hybrid RAG

`ElasticsearchKeywordIndex`, in the same module, is a `KeywordIndex` over an index of its own on the same cluster:
the keyword leg of a hybrid search, so a RAG over Elasticsearch needs no second database for it, and its keyword
index outlives the process ([#4421](https://github.com/llm4s/llm4s/issues/4421)). Give it an index name of its own:

```scala
import org.llm4s.rag.RAG
import org.llm4s.vectorstore.elasticsearch._

val vectors  = config.withIndex("docs-vectors")
val keywords = config.withIndex("docs-keywords") // never the vector store's index

for {
  store <- ElasticsearchVectorStore(vectors)
  index <- ElasticsearchKeywordIndex(keywords) // or (keywords, SearchTextAnalyzer.English)
} yield RAG.builder().withVectorStore(store).withKeywordIndex(index)
```

- **Index**: created on the first write with `"dynamic": "strict"`: `id` as `keyword`, `content` as `text` analysed by
  the `SearchTextAnalyzer` given (`standard` by default: Unicode words, lower case, no stopwords; `english` and the
  other language analyzers also stem and drop stopwords), and the metadata kept and filtered exactly as the vector
  store keeps it, so a filter selects the same chunks in both legs. A vector store pointed at it has its writes
  refused, and an index that holds vectors is refused as a keyword index by every read, write and delete, `clear()`
  included, with a `ConfigurationError`, so the vector store's index is never deleted through it. An existing
  index keeps the analyzer it was created with; for one of your own (synonyms, say), create the index beforehand with
  that mapping and the analyzer in its settings, and name it with `SearchTextAnalyzer.named`.
- **Search**: a `match` query on the content, ranked by BM25, its `_score` the score, highest first and not
  normalised (fusion by rank, the default, does not need it). The text is read as words, never as query syntax, so
  quotes, `AND`, `*` and `:` are searched for, and a document needs only one of the words. `searchWithHighlights`
  marks the matched words with `<b>` in one fragment of about `snippetLength` characters. `topK` is at most 10,000.
  A query is one clause per distinct word, so one with more distinct words than the cluster's clause limit
  (`indices.query.bool.max_clause_count`: 1,024 on OpenSearch, scaled with the heap on Elasticsearch) is refused with
  `too_many_clauses`, failing a hybrid search with it; shorten a long pasted text before searching. Highlighting reads
  at most `index.highlight.max_analyzed_offset` characters of a document (1,000,000), so `searchWithHighlights` fails
  when a result is longer; RAG's chunks are far shorter.
- **Writes**: `_bulk` requests of 500 documents or 20 MB, re-indexing an id replaces its document, and `update` is one
  write. `deleteByPrefix` is a literal `prefix` query on the id. `clear()` deletes the index.

Reads, refreshes and errors behave as the vector store's do. `ElasticsearchKeywordIndexContractSpec` and
`HybridRAGOnElasticsearchSpec` in `modules/it` run it against a real cluster.
