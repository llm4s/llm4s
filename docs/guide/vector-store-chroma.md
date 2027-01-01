---
layout: page
title: Chroma
description: "Use a Chroma server (REST API v2) as an LLM4S vector store with similarity search and metadata filters, from llm4s-vectorstore-chroma."
search_title: "Chroma vector store for Scala RAG"
nav_order: 11
parent: Vector Store
grand_parent: RAG and Data
type: guide
module: llm4s-vectorstore-chroma
since: "1.2.0"
---

# Chroma
{: .no_toc }

Similarity search and metadata filtering over a Chroma server using REST API v2.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

`ChromaVectorStore` talks directly to Chroma's **REST API v2** (`/api/v2/tenants/{tenant}/databases/{database}/collections`)
through core's `Llm4sHttpClient`, with no Chroma SDK dependency. It targets Chroma 1.x servers (Chroma 1.0 removed the
legacy `/api/v1` endpoints). It lives in its own module (Experimental):

```sbt
libraryDependencies += "org.llm4s" %% "llm4s-vectorstore-chroma" % llm4sVersion
```

```scala
import org.llm4s.security.Secret
import org.llm4s.vectorstore.chroma._

// Local server without authentication:
// docker run -p 8000:8000 chromadb/chroma:1.5.5
val local = ChromaVectorStore.local(collection = "my-vectors")

// Remote server or Chroma Cloud with token auth:
val token = "your-chroma-token" // from your secret store
val config = ChromaConfig("https://api.trychroma.com")
  .withTenant("my-tenant")
  .withDatabase("my-database")
  .withCollection("my-vectors")
  .withAuthToken(Secret(token))
  .withDistanceMetric(ChromaDistanceMetric.Cosine) // or L2, InnerProduct
  .withDimensions(1536)                              // unset: the first record's size
val store = ChromaVectorStore(config)
```

Or from configuration, at the app edge:

```hocon
llm4s.vectorstore.chroma {
  baseUrl        = "https://api.trychroma.com" # CHROMA_URL; default http://localhost:8000
  tenant         = "my-tenant"                 # CHROMA_TENANT; default default_tenant
  database       = "my-database"               # CHROMA_DATABASE; default default_database
  collection     = "my-vectors"                # CHROMA_COLLECTION; default llm4s-vectors
  authToken      = ${?CHROMA_AUTH_TOKEN}       # sent as x-chroma-token; unset: no authentication
  distanceMetric = cosine                      # cosine | l2 | ip
  dimensions     = 1536
  # timeout      = 30 seconds
}
```

```scala
import org.llm4s.config.ChromaVectorStoreConfigLoader
import org.llm4s.vectorstore.chroma.ChromaVectorStore

val store = for {
  config <- ChromaVectorStoreConfigLoader.default()
  store  <- ChromaVectorStore(config)
} yield store
```

## How it maps onto Chroma

- **Collections**: created on the first upsert when missing (`POST .../collections` with `get_or_create: true`), using
  the configured distance space in both `metadata.hnsw:space` and `configuration.hnsw.space`. Reads of a missing
  collection answer as an empty store; deletes and `clear()` succeed on a missing collection.
- **Records**: each record stores its embedding, optional content (in `documents`), user metadata, and two internal
  metadata keys: `_llm4s_seq` (a monotonic write sequence number for insertion-order `list`) and `_llm4s_has_content`
  (`"1"` or `"0"` so `None` and `Some("")` round-trip cleanly). These internal keys also ensure Chroma never receives an
  empty metadata object, which Chroma rejects. User metadata keys starting with `_llm4s_` or equal to `chroma:document`
  are refused with a `ValidationError` on writes and in filters. Because Chroma merges metadata on upsert, each upsert
  group first reads existing metadata for those IDs and sends `null` for any key dropped by the new record. Use one
  writer per ID when filters on a metadata key decide who may see a record, because two concurrent upserts can leave a
  key from each.
- **Batches**: `upsertBatch`, `getBatch`, `deleteBatch`, and internal paging use at most 300 records or IDs per request
  to match Chroma Cloud quotas (300 records per write, 300 results returned). `upsertBatch` also splits chunks at a
  32 MB encoded JSON limit (below Chroma's ~40 MB default payload limit) and writes floats in short form (`f.toString`).
  Non-finite floats and dimension mismatches are rejected before sending.
- **Search**: `POST .../collections/{collection_id}/query` sends `query_embeddings`, `n_results`, optional `where`, and
  `include: ["documents", "metadatas", "distances", "embeddings"]`. Distances are converted to `[0, 1]` scores using
  the collection's reported `configuration_json.hnsw.space`, then `configuration_json.spann.space` (for Chroma Cloud
  SPANN collections), falling back to `metadata.hnsw:space` and then the configured `distanceMetric`: `1 - distance / 2` for `cosine` and `ip` (matching `(1 + cos) / 2` on cosine space), and
  `1 / (1 + distance)` for `l2`.
- **Auth and errors**: when `authToken` is set, requests send the `x-chroma-token` header; plain `http://` with a token
  is refused except for loopback hosts (`localhost`, `127.0.0.0/8`, `[::1]`). `401`/`403` map to `AuthenticationError`,
  `429` to `RateLimitError`, dimension-mismatch `400`/`422` replies to `ValidationError`, transport failures pass
  through as `NetworkError` or `TimeoutError`, and other non-2xx statuses map to `ServiceError` with a redacted body.

## Metadata filter mapping

Chroma's `where` clause uses MongoDB-style operators. Operators Chroma cannot evaluate accurately without silent wrong
results are refused with `ValidationError`:

| `MetadataFilter` | Chroma `where` | Status |
|---|---|---|
| `All` | omitted | Supported |
| `Equals(key, value)` | `{key: {"$eq": value}}` | Supported |
| `In(key, values)` (non-empty) | `{key: {"$in": [...]}}` | Supported |
| `In(key, Set.empty)` | short-circuited locally (matches nothing) | Supported |
| `And(left, right)` | `{"$and": [left, right]}` | Supported |
| `Or(left, right)` | `{"$or": [left, right]}` | Supported |
| `Not(All)` | short-circuited locally (matches nothing) | Supported |
| `Not(Equals(key, value))` | `{key: {"$ne": value}}` (includes missing keys in Chroma 1.x) | Supported |
| `Not(In(key, values))` (non-empty) | `{key: {"$nin": [...]}}` (includes missing keys in Chroma 1.x) | Supported |
| `Not(In(key, Set.empty))` | omitted (matches all) | Supported |
| `Not(And / Or / Not)` | pushed down via De Morgan's laws | Supported |
| `HasKey`, `Not(HasKey)` | — (Chroma has no `$exists` operator) | Refused (`ValidationError`) |
| `Contains`, `Not(Contains)` | — (Chroma `where` `$contains` checks array metadata, not string substrings; `where_document` searches document text only) | Refused (`ValidationError`) |
| `Gt`, `Gte`, `Lt`, `Lte` | — (llm4s metadata is `Map[String, String]`; Chroma range operators require numeric metadata values) | Refused (`ValidationError`) |
| `CompareInteger`, `CompareTime` | — (not supported on string metadata by Chroma) | Refused (`ValidationError`) |
| `ContainsAny`, `ContainsAll` | — (llm4s encodes lists as JSON-array strings rather than native arrays) | Refused (`ValidationError`) |

## Limits to know

- Collection names must be 3–512 characters, start and end with a lowercase letter or digit, contain only lowercase
  letters, digits, `.`, `_`, or `-`, not contain `..`, and not be an IPv4 address.
- Because Chroma has no filtered `/count` endpoint, filtered `count`, `list`, `deleteByPrefix`, and `deleteByFilter`
  page through `POST .../get` internally; `list` pages through IDs and metadata first and then fetches documents and
  embeddings only for the requested page.
- `ChromaVectorStoreContractSpec` in `modules/it` (`@Docker` tier, `CHROMA_TEST_URL`) runs `VectorStoreContract`
  against `chromadb/chroma:1.5.5`.
