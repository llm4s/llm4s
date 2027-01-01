---
layout: page
title: Redis and Valkey
description: "Use Redis (Redis 8+, Redis Stack) or Valkey as an LLM4S vector store with KNN search, and Redis as its BM25 keyword index for hybrid RAG."
search_title: "Redis and Valkey vector store for Scala RAG"
nav_order: 5
parent: Vector Store
grand_parent: RAG and Data
type: guide
module: llm4s-vectorstore-redis
---

# Redis and Valkey
{: .no_toc }

KNN search over a vector index in the Redis or Valkey you already run.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

`RedisVectorStore` keeps the vectors as hashes in a Redis server with the Redis Query Engine (Redis Stack, or Redis 8
and later, where search is built in) or a Valkey server with the `valkey-search` module (the `valkey-bundle` image),
and searches them through a vector index. Redis speaks RESP rather than HTTP, so the module brings a client library,
[Jedis](https://github.com/redis/jedis) (MIT); it stays out of the store's API. It lives in its own module
(Experimental):

```scala
libraryDependencies += "org.llm4s" %% "llm4s-vectorstore-redis" % llm4sVersion
```

```scala
import org.llm4s.security.Secret
import org.llm4s.vectorstore.redis._

// Local server without authentication:
// docker run -p 6379:6379 redis/redis-stack-server:7.4.0-v8   (or valkey/valkey-bundle:9.0.6)
val local = RedisVectorStore.local(index = "my-vectors")

// A remote server: TLS, an ACL user and a password
val password = "your-password" // from your secret store
val config = RedisConfig("redis.example.com", port = 6380)
  .withTls(true)
  .withUsername("app")
  .withPassword(Secret(password))
  .withIndex("my-vectors")
  .withDistanceMetric(RedisDistanceMetric.Cosine) // or InnerProduct, L2
  .withAlgorithm(RedisVectorAlgorithm.Hnsw)       // or Flat
  .withDimensions(1536)                           // unset: the first record's size
val store = RedisVectorStore(config)
```

Or from configuration, at the app edge:

```hocon
llm4s.vectorstore.redis {
  host           = "redis.example.com"   # REDIS_HOST; default localhost
  port           = 6380                  # REDIS_PORT; default 6379
  tls            = true                  # REDIS_TLS; default false
  username       = ${?REDIS_USERNAME}    # unset: the default user
  password       = ${?REDIS_PASSWORD}    # unset: no authentication
  index          = "my-vectors"          # REDIS_VECTOR_INDEX; default llm4s-vectors
  distanceMetric = COSINE                # COSINE | IP | L2
  algorithm      = HNSW                  # HNSW | FLAT
  dimensions     = 1536
  # m              = 24                  # HNSW links per node; unset: the server's default (index creation and HNSW only)
  # efConstruction = 256                 # HNSW build effort; unset: the server's default (index creation and HNSW only); Valkey refuses values above 4096
  # keyPrefix    = "my-vectors:"         # default "<index>:"
  # database     = 0
  # timeout      = 10 seconds
}
```

```scala
import org.llm4s.config.RedisVectorStoreConfigLoader

val store = for {
  config <- RedisVectorStoreConfigLoader.default()
  store  <- RedisVectorStore(config)
} yield store
```

How it maps onto Redis:

- **Records**: each record is a hash at `<keyPrefix><id>`, holding the ID, the content, the metadata as a JSON object,
  the vector as little-endian `FLOAT32` bytes, a write sequence number, and the metadata again as encoded tags.
  `upsert` and `upsertBatch` send one `HSET` per record that sets every field, so an upsert replaces the whole record,
  and a reader finds the old record or the new one, never none. A batch goes in pipelines of at most 500 records and
  stops at the first pipeline that fails. The records before that pipeline stay written, and some of the records in it
  may be written too. Send the batch again after a failure: that is safe, and writes every record.
  A record whose size differs from the index's is refused before anything is sent.
- **Index**: created on the first upsert when it does not exist (`FT.CREATE ... ON HASH PREFIX 1 <keyPrefix>`), with
  the `VECTOR` field (`embedding`: the configured algorithm, distance and size), a sortable `NUMERIC` field for write
  order, and two `TAG` fields for metadata. An index that exists is used as it is. Reads of an index that does not
  exist yet answer as an empty store. `clear()` drops the index and deletes the store's keys; the next upsert creates
  it again.
- **Search**: a KNN query, `(<filter>)=>[KNN k @embedding $BLOB]`, so the filter is a pre-filter and `topK` results come
  back when that many records match. Redis reports a distance; the score is `1 - distance / 2` for `COSINE` and `IP`
  (that is `(1 + cosine) / 2`) and `1 / (1 + distance)` for `L2`, clamped to `[0, 1]`.
- **Filters**: any metadata value can be filtered on; they are all strings. The schema of a search index is fixed and
  metadata keys are not, so every entry is one tag of a `TAG` field, encoded (hex bytes) so that no value can clash
  with the tag separator, case folding, whitespace trimming or query escaping. `Equals` and `In` match entries,
  `HasKey` matches keys, `Contains` is a wildcard query (`w'...'`), and `And`, `Or` and `Not` combine clauses. An
  empty `In` matches nothing and is answered without a query.
- **Deletes**: `delete` and `deleteBatch` are one `DEL`. `deleteByPrefix` walks the store's keys with `SCAN`;
  `deleteByFilter` deletes the matching records a page at a time. Both return the number deleted.
- **Timeout**: `timeout` limits each command or pipeline as a whole: sending it, waiting, and reading the reply. When the
  time is up the store closes that connection, and the next call opens a new one. Waiting for a free connection is not
  included: a store has at most 8, so with more calls at once a call can take longer.
- **Errors**: a connection failure is a `NetworkError` (a `TimeoutError` when the time is up),
  refused credentials (`NOAUTH`, `WRONGPASS`, `NOPERM`) an `AuthenticationError`, and any other error reply a
  `ProcessingError` with the server's message.

Valkey: the `valkey-search` in Valkey 9.0 (`valkey-bundle:9.0`) answers only vector queries. On it `upsert`, `get`,
`getBatch`, `delete`, `deleteBatch`, `deleteByPrefix`, `clear` and `search` with every filter but `Contains` work (the
index is created without `SORTABLE`, which it refuses), while `count` and `stats` over an index, `list` and
`deleteByFilter` are refused with the server's message, as is `Contains`, which has no wildcard query there.

Limits to know: `Contains` needs the Redis Query Engine 2.6 or later. A wildcard expands to at most
`search-max-prefix-expansions` distinct values (200 by default), so `Contains` over a key with more distinct values than that may miss records. A search reply holds at most
`search-max-search-results` records (10,000 by default), which bounds `topK` and `list`'s `offset + limit`. `count`,
`list` and `deleteByFilter` lift the server's query time limit (`search-timeout`, 500 ms by default) for their queries,
since past it Redis answers with what it found so far and no error; they stay bounded by the store's `timeout`.
`search` keeps the limit, so on a slow server a search may return fewer matches than `topK`. The store
connects to one standalone server, not a cluster, and the Redis Query Engine indexes only database 0 on most
deployments. `deleteByPrefix` and `clear()` scan the keyspace. Without `tls` the password crosses the network in clear
text: keep that to a trusted network. `RedisVectorStoreSpec` and `ValkeyVectorStoreSpec` in `modules/it` (`@Docker`
tier, `REDIS_TEST_URL` and `VALKEY_TEST_URL`) run every operation against real servers.

## Keyword search for hybrid RAG

`RedisKeywordIndex`, in the same module, is a `KeywordIndex` over a full-text search index of its own on the same
Redis: the keyword leg of a hybrid search, so a RAG over Redis needs no second database for it, and its keyword index
outlives the process ([#4598](https://github.com/llm4s/llm4s/issues/4598)). Give it an index name of its own:

```scala
import org.llm4s.rag.RAG
import org.llm4s.vectorstore.redis._

val vectors  = config.withIndex("docs-vectors")
val keywords = config.withIndex("docs-keywords") // never the vector store's index

for {
  store <- RedisVectorStore(vectors)
  index <- RedisKeywordIndex(keywords)
} yield RAG.builder().withVectorStore(store).withKeywordIndex(index)
```

- **Documents**: each is a hash at `llm4s-keyword-index:<keyPrefix><id>`. The fixed namespace in front keeps the keys
  apart from the vector store's, even when both configs share a `keyPrefix`, so indexing a chunk's keywords never
  replaces its vector. A hash holds the ID, the content and the metadata as written, which
  `get` and search read back, and what is searched: `terms`, the content's words, `grams`, the two-character
  sequences of its Chinese, Japanese and Korean text, and the metadata tags the vector store writes, so a filter
  selects the same chunks in both legs. Re-indexing an ID replaces its document.
- **Words**: llm4s cuts documents and queries into words itself, at any character that is not a letter, a digit, a
  combining mark or `_`, rather than leaving it to the server's tokenizer, which splits only at ASCII punctuation:
  so a word in curly quotes or guillemets is found by the word alone. A run of `_` alone is no word. Words are
  matched without regard to case (llm4s lower-cases a query's ASCII letters, since the server leaves `5E3` or `INF`
  as typed, and the server folds every other letter), with English stemming and no stopwords. Han, Hiragana, Katakana and Hangul are written without spaces, so their text is
  indexed as overlapping character pairs, and a word anywhere inside it is found.
- **Index**: created on the first write when it does not exist (`FT.CREATE ... STOPWORDS 0`). An index that holds
  vectors is refused with a `ConfigurationError` by every write and delete, `clear()` included, so a keyword index
  pointed at the vector store's index never touches its records.
- **Search**: the query is read as words, never as query syntax, so quotes, `AND`, `*` and `:` are searched for, and a
  document needs only one of the words. Results are ranked by BM25 (`BM25STD`, or `BM25` on a server before Redis 7.4),
  highest first and not normalised; fusion by rank, the default, does not need them to be. `searchWithHighlights`
  marks the matched words with `<b>` in one fragment of about `snippetLength` characters, taken from the indexed words,
  so without the content's punctuation. `topK` is at most `search-max-search-results` (10,000 by default).
- **Deletes**: `deleteByPrefix` and `clear()` walk the index's keys with `SCAN`; `clear()` also drops the index.
  `count()` and `stats()` lift the server's query time limit, as the vector store's `count` does, so they never
  return part of the index as the whole.

The full-text search needs Redis: `valkey-search` has none. `RedisKeywordIndexContractSpec` and
`HybridRAGOnRedisSpec` in `modules/it` (`REDIS_TEST_URL`) run it against a real server.
