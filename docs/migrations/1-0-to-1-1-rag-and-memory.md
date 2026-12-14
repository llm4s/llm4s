---
layout: page
title: "Upgrading from 1.0 to 1.1: RAG and memory"
description: "What to change in RAG, vector stores, knowledge graphs and agent memory when upgrading LLM4S from 1.0 to 1.1."
search_title: "Upgrade LLM4S RAG and memory from 1.0 to 1.1"
parent: Migrations
nav_order: 2
cites_issues: all
type: upgrade
since: 1.1.0
---

# Upgrading from 1.0 to 1.1: RAG and memory
{: .no_toc }

These are the notes for upgrading from 1.0.x to 1.1.0 in `llm4s-rag`, the vector stores,
`llm4s-knowledgegraph`, `llm4s-eval` and the memory modules. Everything else is on [Upgrading from 1.0 to
1.1](1-0-to-1-1).
{: .fs-6 .fw-300 }

## On this page
{: .no_toc .text-delta }

- [RAG, embeddings and vector stores](#group-rag-embeddings-and-vector-stores)
  - [`org.llm4s.eval.dataset` ships in `llm4s-eval`](#orgllm4sevaldataset-ships-in-llm4s-eval-3431)
  - [Metadata filters on the SQL stores agree with `SQLiteVectorStore`](#metadata-filters-on-the-sql-stores-agree-with-sqlitevectorstore-2996)
  - [Collection permissions fail closed, and a leaf holding documents keeps them](#collection-permissions-fail-closed-and-a-leaf-holding-documents-keeps-them-2990-2991)
  - [A permission re-ingest replaces the document, and `dropSchema` deletes what was in a collection](#a-permission-re-ingest-replaces-the-document-and-dropschema-deletes-what-was-in-a-collection-2988-2992)
  - [Keyword search replaces on re-index, reads free text, and survives a failing leg](#keyword-search-replaces-on-re-index-reads-free-text-and-survives-a-failing-leg-2994-2995)
  - [Vector scores share one scale, and the stores' writes and schema are safe to repeat](#vector-scores-share-one-scale-and-the-stores-writes-and-schema-are-safe-to-repeat-3004-3005-3006-3007-3015-3016)
  - [Vector stores agree on dotted keys, list order and large batches](#vector-stores-agree-on-dotted-keys-list-order-and-large-batches-3167-3351-3025)
  - [Postgres index names fit, `fromJdbc` keeps the URL, and keyword search takes CJK and custom configurations](#postgres-index-names-fit-fromjdbc-keeps-the-url-and-keyword-search-takes-cjk-and-custom-configurations-3374-3026)
  - [Permission RAG: explicit visibility and reads for one user](#permission-rag-explicit-visibility-and-reads-for-one-user-3350)
  - [RAG ingest batches embeddings, sync reports failures, and path ingest uses the loaders](#rag-ingest-batches-embeddings-sync-reports-failures-and-path-ingest-uses-the-loaders-3001-3002-3003-3014-3021)
  - [RAG counts read the store, and an answer with nothing retrieved skips the model](#rag-counts-read-the-store-and-an-answer-with-nothing-retrieved-skips-the-model-3022-3021)
  - [RAG answers fit a token budget, cite their sources, and fence what was retrieved](#rag-answers-fit-a-token-budget-cite-their-sources-and-fence-what-was-retrieved-3024)
  - [Chunks stay within `maxSize`, crawl patterns match, and extraction keeps structure](#chunks-stay-within-maxsize-crawl-patterns-match-and-extraction-keeps-structure-3009-3010-3011-3012-3013)
  - [Rerankers report failure, and RAG evaluation scores change](#rerankers-report-failure-and-rag-evaluation-scores-change-3008-3017-3018-3019-3020)
  - [Loaders: sync skips unchanged objects, file ids are normalised, and hidden directories are skipped](#loaders-sync-skips-unchanged-objects-file-ids-are-normalised-and-hidden-directories-are-skipped-3027-3023)
  - [`llm4s-rag-testkit`, a new module](#llm4s-rag-testkit-a-new-module-3000)
  - [A directory that cannot be listed fails `sync`, and robots.txt follows RFC 9309](#a-directory-that-cannot-be-listed-fails-sync-and-robotstxt-follows-rfc-9309-2998-2999)
  - [`RAG.clear` resets the registry, reranked search honours `topK`, and a shared document follows its latest source](#ragclear-resets-the-registry-reranked-search-honours-topk-and-a-shared-document-follows-its-latest-source-3914-3919-3920)
- [Knowledge graphs](#group-knowledge-graphs)
  - [GraphRAG is refused in every mode on a `RAG` with a `SearchIndex`](#graphrag-is-refused-in-every-mode-on-a-rag-with-a-searchindex-2964)
  - [GraphRAG summarises in parallel, resumes, and reuses unchanged summaries](#graphrag-summarises-in-parallel-resumes-and-reuses-unchanged-summaries-2981)
  - [GraphRAG no longer writes community nodes into your graph store](#graphrag-no-longer-writes-community-nodes-into-your-graph-store-2965)
  - [`KnowledgeGraphGenerator.extract` takes a `DocumentSource` and namespaces node ids](#knowledgegraphgeneratorextract-takes-a-documentsource-and-namespaces-node-ids-2966-2963)
  - [`Neo4jGraphStore` reserves `llm4s_` keys, round-trips properties, and `executeRead` returns `ujson` values](#neo4jgraphstore-reserves-llm4s_-keys-round-trips-properties-and-executeread-returns-ujson-values-2969)
  - [`JsonGraphStore.save` validates and updates the store; writes are atomic](#jsongraphstoresave-validates-and-updates-the-store-writes-are-atomic-2968)
  - [Graph stores share one contract: Neo4j relationship types, self-loops, ordering and schema](#graph-stores-share-one-contract-neo4j-relationship-types-self-loops-ordering-and-schema-2970)
  - [Graph stores refuse an empty or whitespace-only relationship type](#graph-stores-refuse-an-empty-or-whitespace-only-relationship-type-3334)
  - [Knowledge graph provenance is persisted, and Graph QA cites documents](#knowledge-graph-provenance-is-persisted-and-graph-qa-cites-documents-2979)
  - [`RAG` keeps the knowledge graph in step with the document lifecycle](#rag-keeps-the-knowledge-graph-in-step-with-the-document-lifecycle-2980)
  - [Knowledge graph extraction is tolerant and reports per document](#knowledge-graph-extraction-is-tolerant-and-reports-per-document-2978)
  - [Knowledge graph prompts fence untrusted text, and generated native queries are read-only](#knowledge-graph-prompts-fence-untrusted-text-and-generated-native-queries-are-read-only-2982)
  - [An edge is identified by source, target and relationship](#an-edge-is-identified-by-source-target-and-relationship-2977)
  - [`GraphStore` gains batch writes and paged reads](#graphstore-gains-batch-writes-and-paged-reads-2976)
  - [`EntityLinker` merges transitively and keeps provenance; schema extraction enforces the schema](#entitylinker-merges-transitively-and-keeps-provenance-schema-extraction-enforces-the-schema-2967-2962-2971)
  - [`EntityLinker` reports the property values a merge drops](#entitylinker-reports-the-property-values-a-merge-drops-3335)
  - [Graph queries: robust translation, bounded execution, and QA context the question picks](#graph-queries-robust-translation-bounded-execution-and-qa-context-the-question-picks-2973-2974-2975)
  - [GraphRAG Hybrid shows its evidence; seeds match whole words](#graphrag-hybrid-shows-its-evidence-seeds-match-whole-words-2972)
  - [Graph schema prompts read `GraphStore.schema`; GraphRAG can route to Hybrid](#graph-schema-prompts-read-graphstoreschema-graphrag-can-route-to-hybrid-3336)
  - [`llm4s-knowledgegraph-postgres`, a new module](#llm4s-knowledgegraph-postgres-a-new-module-2985)
- [Memory](#group-memory)
  - [Memory stores embed what they store, and `PostgresMemoryStore` filters like `matches`](#memory-stores-embed-what-they-store-and-postgresmemorystore-filters-like-matches-3030-3031)
  - [`SemanticMemoryMiddleware` bounds only what it wrote, and tenants never share storage](#semanticmemorymiddleware-bounds-only-what-it-wrote-and-tenants-never-share-storage-3032-3034)
  - [`PostgresMemoryStore` table names of up to 63 characters](#postgresmemorystore-table-names-of-up-to-63-characters-3382)
  - [Memory eviction ranks and deletes inside the store](#memory-eviction-ranks-and-deletes-inside-the-store-3328)
  - [`llm4s-memory-testkit`, a new module](#llm4s-memory-testkit-a-new-module-3329)
  - [Recalled memories are fenced as untrusted data, one line each](#recalled-memories-are-fenced-as-untrusted-data-one-line-each-3033)
  - [Consolidation keeps its sources' scope, and never replaces them with a cut summary](#consolidation-keeps-its-sources-scope-and-never-replaces-them-with-a-cut-summary-3035)
  - [Memory stores share one contract and one score rule](#memory-stores-share-one-contract-and-one-score-rule-3036-3037-3038)
  - [One SQLite schema for both memory stores, and `SemanticMemoryMiddleware` releases what it opens](#one-sqlite-schema-for-both-memory-stores-and-semanticmemorymiddleware-releases-what-it-opens-3039-3040)

## RAG, embeddings and vector stores {#group-rag-embeddings-and-vector-stores}

### `org.llm4s.eval.dataset` ships in `llm4s-eval` {#orgllm4sevaldataset-ships-in-llm4s-eval-3431}

Issue: [#3431](https://github.com/llm4s/llm4s/issues/3431).

Nothing to change for most builds. `org.llm4s.eval.dataset` (`Dataset`, `Example`, `DatasetStore`, `JsonlCodec`,
`JsonSchemaValidator`) moved from `llm4s-rag` to the new module `llm4s-eval`, with the same package, names and Beta
tier, and `llm4s-rag` now depends on `llm4s-eval`, so a build that depends on `llm4s-rag` still has it, in source and
in binary.

**Who is affected:** a build that uses the dataset package and excludes `llm4s-rag`'s transitive dependencies. Add
`llm4s-eval` at the same version (the BOM pins both):

```scala
libraryDependencies += "org.llm4s" %% "llm4s-eval" % llm4sVersion
```

A build that uses only the datasets can depend on `llm4s-eval` alone, which needs `llm4s-core` and none of RAG's
dependencies. Mixing an older `llm4s-rag` with `llm4s-eval` puts the classes on the classpath twice; keep the two at
one version. See [RFC 0013](../rfcs/0013-llm4s-eval).

### Metadata filters on the SQL stores agree with `SQLiteVectorStore` {#metadata-filters-on-the-sql-stores-agree-with-sqlitevectorstore-2996}

Issue: [#2996](https://github.com/llm4s/llm4s/issues/2996).

`llm4s-rag` is Beta, and no signature changed. `PgVectorStore`, `PgKeywordIndex`, `PgSearchIndex` and
`SQLiteKeywordIndex` now select the records that `SQLiteVectorStore` selects for a `MetadataFilter`.

| Before (1.0.0) | After |
|---|---|
| `Contains` on the Postgres stores was a `LIKE`, so `%` and `_` in the substring were wildcards | `Contains` is a literal substring test: `%` and `_` match only themselves |
| `SQLiteKeywordIndex`'s `Contains` was a `LIKE`: wildcards, and case-insensitive for ASCII letters | It is literal and case-sensitive, like every other SQL store |
| `Not(Equals(...))`, `Not(Contains(...))` and `Not(In(...))` left out records without the key, so `deleteByFilter(Not(...))` deleted fewer rows on Postgres | Those records are kept, and deleted |
| `HasKey` failed on the Postgres stores, an empty `In` was a syntax error, and `PgSearchIndex` read `Not(All)` as no condition | `HasKey` works, and an empty `In` and `Not(All)` match nothing |

`MetadataFilter` has no case-insensitive match. If you relied on `SQLiteKeywordIndex`'s case folding, store a
lower-cased copy of the value under its own key when you index, such as `"title_lc" -> title.toLowerCase`. Then filter
with `Contains("title_lc", query.toLowerCase)`. Neither form of `Contains` takes a pattern, so a wildcard search
needs its own key, such as a prefix stored separately, or filtering in your code after the search.

### Collection permissions fail closed, and a leaf holding documents keeps them {#collection-permissions-fail-closed-and-a-leaf-holding-documents-keeps-them-2990-2991}

Issues: [#2990](https://github.com/llm4s/llm4s/issues/2990), [#2991](https://github.com/llm4s/llm4s/issues/2991).

`llm4s-rag` is Beta. `CollectionStore` gains `effectiveAccess` (with a default) and `EffectiveAccess`;
`getEffectivePermissions` and `Collection.canQuery` are deprecated.

| Before (1.0.0) | After |
|---|---|
| `canQuery` on a public child of a restricted parent was `true` for everyone, and so was it when the parent's and child's sets were disjoint; a search denied both | `canQuery` gives the answer `findAccessible` and a search give: a non-admin needs a principal at every restricted level |
| A child could only name principals listed by its parent: `company` (`employees`) with `company/executive` (`managers`) was a `ValidationError` | Any principals are accepted. A public child of a restricted parent is still refused |
| `getEffectivePermissions` returned the intersection of the levels, empty meaning public, so disjoint levels read as public | It returns an error where the intersection is empty. Use `effectiveAccess`: `Public`, `Restricted(levels)` or `Nobody` |
| `create` or `ensureExists` of a child under a leaf made it a non-leaf, and its documents dropped out of every search; a failed child insert still demoted the parent | A leaf holding documents is refused a child (`ValidationError`), and the demotion and insert are one transaction. Search covers non-leaf collections, so documents an earlier version hid are found again |

`Collection.canQuery` checks only that collection's own `queryableBy`: call `CollectionStore.canQuery`, or
`effectiveAccess(path).map(_.permits(auth))`. Code that read an empty `getEffectivePermissions` as public should
match on `effectiveAccess` instead:

```scala
collections.effectiveAccess(path).map {
  case EffectiveAccess.Public             => "public"
  case EffectiveAccess.Restricted(levels) => levels.map(l => s"${l.path.value}: ${l.anyOf.size}").mkString(", ")
  case EffectiveAccess.Nobody             => "admins only"
}
```

To give children to a leaf that holds documents, clear it (`clearCollection`) and ingest those documents into a
child. A collection an earlier version made a non-leaf keeps its documents, which are searchable again, but it still
takes no new ones.

### A permission re-ingest replaces the document, and `dropSchema` deletes what was in a collection {#a-permission-re-ingest-replaces-the-document-and-dropschema-deletes-what-was-in-a-collection-2988-2992}

Issues: [#2988](https://github.com/llm4s/llm4s/issues/2988), [#2992](https://github.com/llm4s/llm4s/issues/2992).

`llm4s-rag` is Beta. `SearchIndex` gains `moveDocument` (with a default) and `RAG` gains `moveWithPermissions`.

| Before (1.0.0) | After |
|---|---|
| `PgSearchIndex.ingest` (and `ingestWithPermissions`) of a document id already in the collection upserted by chunk id: chunks past the new count kept the old text and the old `readableBy` | The document's old chunks in that collection are deleted in the insert's transaction: a re-ingest replaces it |
| Ingesting the id into another collection left the old copy, with no way to move it | Still a second copy. `moveWithPermissions` / `SearchIndex.moveDocument` delete it from every other collection, in the same transaction for `PgSearchIndex` |
| `dropSchema` dropped the permission columns and tables and kept every row, which a migration then made public | It deletes every row in a collection first, in one transaction, keeping rows in none (a plain `PgVectorStore`'s). It refuses, changing nothing, while another vectors table holds rows in the shared collections |
| `runFullMigration(conn, table)` moved every row in no collection into a public `default`, with `readable_by` reset to `'{}'` | `runFullMigration(conn, table, into)` moves them into `into`, which must exist and be a leaf; `readable_by` is kept. A row `ingest` wrote that lost its collection is skipped |
| `MigrationStats(tablesCreated, indexesCreated, defaultCollectionId, vectorsMigrated)` | `MigrationStats(tablesCreated, indexesCreated, collectionId, vectorsMigrated, vectorsSkipped)` |

To keep migrating into the public `default` collection, create it and name it:

```scala
for {
  _     <- PgSchemaManager.initializeSchema(conn)
  _     <- PgSchemaManager.createDefaultCollection(conn)
  stats <- PgSchemaManager.runFullMigration(conn, "vectors", CollectionPath.unsafe("default"))
} yield stats
```

`migrateExistingVectors(conn, table, collectionId)` now refuses a collection that does not exist or is not a leaf.
A database `dropSchema` was run on before this release may still hold rows `ingest` wrote, with ids
`coll-<collectionId>-<docId>-chunk-<n>` and no permissions: no permission query returns them, the migration skips
them (`vectorsSkipped`), and a plain `PgVectorStore` on the table still reads them. Check them and delete them, for
example with `DELETE FROM vectors WHERE collection_id IS NULL AND id ~ '^coll-[0-9]+-'`.

`dropSchema` and the migration resolve each table name through `search_path`, as the index's own SQL does, and work
on the schema-qualified tables. On a connection with auto-commit off they run in a savepoint and leave the commit to
the caller.

### Keyword search replaces on re-index, reads free text, and survives a failing leg {#keyword-search-replaces-on-re-index-reads-free-text-and-survives-a-failing-leg-2994-2995}

Issues: [#2994](https://github.com/llm4s/llm4s/issues/2994), [#2995](https://github.com/llm4s/llm4s/issues/2995).

`llm4s-rag` is Beta. `LegFailurePolicy` is new; `HybridSearcher`, `AsyncHybridSearcher` and `RAGConfig` gain
`legFailurePolicy` and `withLegFailurePolicy`. `RAGConfig` has a new last field, so a positional pattern on it needs
one more `_`.

| Before (1.0.0) | After |
|---|---|
| Re-indexing an id in `SQLiteKeywordIndex` (`index`, `indexBatch`, `update`, and so every re-ingest of a changed document) kept the old full-text row: its old words still found the document | The full-text row is replaced. An index holding stale rows from before is rebuilt from its documents when opened, once |
| A query was FTS5 syntax as soon as it held a `"`: `he said "hi` failed, and a blank query failed | A query is free text. A balanced `"..."` is a phrase and a trailing `*` a prefix; open quotes, `NOT`, `:`, `^` and parentheses are searched as text. A blank query finds nothing |
| Every word was required, so most questions had no keyword hits; `OR` was searched as the word "or" | Every word is optional and BM25 ranks chunks holding more of them first. A bare `AND` or `OR` is dropped |
| A filter key was a JSON path: `a.b` matched nothing and keys with a space, `:` or `/` were refused with an error | A key is matched as written, as in `SQLiteVectorStore`, with bound parameters |
| One failing leg of an RRF or weighted search failed the whole search, including `RAG.query` and a permission query | The search answers from the other leg and logs a WARN. `withLegFailurePolicy(LegFailurePolicy.Fail)` restores the error. A `SearchIndex` without keyword search still fails a fused permission query as a configuration error |

A query that relied on every word being required, or on FTS5 operators, now finds more chunks: put the words that
must appear together in a phrase. Nothing is needed for stale full-text rows; opening the index repairs them.

### Vector scores share one scale, and the stores' writes and schema are safe to repeat {#vector-scores-share-one-scale-and-the-stores-writes-and-schema-are-safe-to-repeat-3004-3005-3006-3007-3015-3016}

Issues: [#3004](https://github.com/llm4s/llm4s/issues/3004), [#3005](https://github.com/llm4s/llm4s/issues/3005), [#3006](https://github.com/llm4s/llm4s/issues/3006), [#3007](https://github.com/llm4s/llm4s/issues/3007), [#3015](https://github.com/llm4s/llm4s/issues/3015), [#3016](https://github.com/llm4s/llm4s/issues/3016).

`llm4s-rag` is Beta. Several behaviours change:

| Before (1.0.0) | After |
|---|---|
| `PgVectorStore`, `PgSearchIndex` and `QdrantVectorStore` scored a hit `cos` clamped at 0, the others `(1 + cos) / 2` | Every store scores `(1 + cos) / 2`: identical 1, orthogonal 0.5, opposite 0. A score threshold tuned on pgvector or Qdrant scores is lower than it should be: map `t` to `(1 + t) / 2` |
| A zero vector made a pgvector or Redis search fail, and scored 0.5 on SQLite | It scores 0 |
| `WeightedScore` min-max normalised each channel, so a channel's only hit, or tied hits, scored 1.0 | Vector scores are kept on their shared scale; keyword scores are saturated against the channel's median, `s / (s + median)` (a lone hit scores 0.5). Equal fused scores are ordered by best rank, then id |
| `PgVectorStore.createHnswIndex` always failed (the column has no dimension) and dropped the old index first | It builds a partial index on `(embedding::vector(n))` per dimension, before dropping the one it replaces; `createHnswIndex(dimensions, m, efConstruction)` builds one for a given dimension. A search scores only rows of its query's dimension and sets `hnsw.ef_search` to at least `topK` |
| `QdrantVectorStore`: `deleteByPrefix` returned `Left` after deleting, `list` repeated its first page, `HasKey` matched nothing, a delete on a store with no collection failed | All fixed; a store built without a client closes the one it built |
| `SQLiteVectorStore` kept every record's content again in an unused `vectors_fts` table | The table is dropped when the store opens |
| The SQLite stores let two threads' writes share one transaction; a failed commit threw | Each store runs one operation at a time; commit and rollback failures are `Left`, and autocommit is restored |
| `SQLiteVectorStore` checked the query's dimension against one arbitrary row | It scores only rows of the query's dimension, and refuses a dimension no row has |
| `PgSchemaManager.initializeSchema` failed the second time outside `public`, and two replicas starting together could fail | It is idempotent in any schema, under an advisory lock |
| `collection_id` was a plain integer | A foreign key to `llm4s_collections` with `ON DELETE RESTRICT` (`NOT VALID`, so rows already there are not checked); deleting a collection that holds chunks fails |
| `PgCollectionStore` with a table name that is no SQL identifier was built; `fromJdbcUrl` threw on a bad port and echoed the URL | The constructor refuses it; `fromJdbcUrl` returns a `Left` and scrubs the URL. `PrincipalId.userOf`, `groupOf` and `UserAuthorization.forUserOf` return a `Result` where `user`, `group` and `forUser` throw |

### Vector stores agree on dotted keys, list order and large batches {#vector-stores-agree-on-dotted-keys-list-order-and-large-batches-3167-3351-3025}

Issues: [#3167](https://github.com/llm4s/llm4s/issues/3167), [#3351](https://github.com/llm4s/llm4s/issues/3351), [#3025](https://github.com/llm4s/llm4s/issues/3025).

`llm4s-rag`, `llm4s-vectorstore-elasticsearch` and `llm4s-vectorstore-redis` are Beta. Every backend now passes the
same `VectorStoreContract` cases for these:

| Before | After |
|---|---|
| Elasticsearch and OpenSearch mapped `metadata` as an object, so a key holding `.` (`"a.b"`) became the path `metadata.a.b`, and a later record with a plain `"a"` key was refused | `metadata` is kept in `_source` but not indexed (`"enabled": false`); filters run on two new `keyword` fields, `metadata_keys` and `metadata_entries`. Any key works, `.` included. **An index created by an earlier release must be reindexed** (below): the store refuses it with a `ConfigurationError` on a write or a filtered read |
| Qdrant read a key holding `.` as a nested path, so `Equals("a.b", ...)` and `HasKey("a.b")` matched nothing | Filters quote the key. A filter on a key holding `"` or `\` is refused with a `ValidationError` (Qdrant's path syntax cannot quote them); such keys are still stored |
| `list` order differed: SQLite and Postgres newest first, Qdrant by point id | Insertion order, oldest first, everywhere, a record written again counting from its latest write. Postgres orders by `created_at, id`, and each row of an `upsertBatch` takes its own `clock_timestamp()`, so pages of a batch neither repeat nor skip; SQLite orders by `created_at, rowid` |
| Qdrant `list` was in point-id order | Each write stores a sequence number under the payload key `llm4s_seq`, and a collection the store creates indexes it; `list` scrolls by it. A collection created by an earlier release keeps point-id order until it is recreated |
| `PgVectorStore.getBatch` and `deleteBatch` failed past 65,535 ids; Qdrant, Elasticsearch and OpenSearch sent a whole batch in one request (HTTP 413 for a few thousand large vectors) | Postgres binds the ids as one array (`= ANY(?)`). Qdrant, Elasticsearch and OpenSearch send 500 records per upsert request and 1,000 ids per get or delete request; a failed chunk fails the call and leaves the chunks before it written |
| Elasticsearch, OpenSearch and Redis remembered that their index existed, so after another process's `clear()` a write recreated it with dynamic mappings (no vector field) or left Redis hashes unindexed | Every write asks whether the index exists, and creates it when it does not |
| `PgSearchIndex` had no way to build an HNSW index | `PgSearchIndex.createHnswIndex()` and `createHnswIndex(dimensions, m, efConstruction)` build the same partial per-dimension indexes as `PgVectorStore` |

Elasticsearch's default `int8_hnsw` index quantises vectors, and its score never falls below `0.5`, so a vector
pointing away from the query scores `0.5` there rather than `0` (checked against Elasticsearch 8.15). Scores of `0.5`
and above, and so the ranking of every hit with a non-negative cosine, are unchanged. An index whose
`dense_vector` field you create with `"index_options": {"type": "hnsw"}` keeps the full floats.

**Reindexing an Elasticsearch or OpenSearch index.** Point a store of this release at a new index and copy the records
across, then switch your application to the new index (or move an alias):

```scala
for {
  old   <- ElasticsearchVectorStore(ElasticsearchConfig(baseUrl = url, index = "docs"))
  fresh <- ElasticsearchVectorStore(ElasticsearchConfig(baseUrl = url, index = "docs-v2"))
  total <- old.count()
  _ <- (0L until total by 500L).foldLeft[Result[Unit]](Right(())) { (acc, offset) =>
         acc.flatMap(_ => old.list(limit = 500, offset = offset.toInt).flatMap(fresh.upsertBatch))
       }
} yield ()
```

Reads of the old index without a filter still work, so the copy above runs on it. `list` pages with `from`, so an
index of more than 10,000 records (`index.max_result_window`) needs that setting raised for the copy, or a
`_reindex` whose script adds `metadata_keys` and `metadata_entries` (each entry is the key's length, `:`, the key,
then the value) into an index created by this release.

### Postgres index names fit, `fromJdbc` keeps the URL, and keyword search takes CJK and custom configurations {#postgres-index-names-fit-fromjdbc-keeps-the-url-and-keyword-search-takes-cjk-and-custom-configurations-3374-3026}

Issues: [#3374](https://github.com/llm4s/llm4s/issues/3374), [#3026](https://github.com/llm4s/llm4s/issues/3026).

`llm4s-rag` is Beta. `SQLiteKeywordIndex.Config` and `PgKeywordIndex.Config` each have a new last field (`tokenizer`,
`url`), so a positional pattern on either needs one more `_`.

| Before (1.0.0) | After |
|---|---|
| A table name of 59 or more characters made the stores' index names collide once Postgres truncated them to 63 bytes, so only the first index was created; a 63-character base name made `PgKeywordIndex`'s `<table>_keyword` the base table itself | A derived name that would not fit is shortened, with a hash of the table name: every index is created. Names that fit are unchanged. A keyword table Postgres had truncated (base names of 56 to 62 characters) is renamed to its new name when the index opens |
| `PgKeywordIndex.Config.fromJdbc` connected to `localhost:5432/postgres` for a URL its pattern did not read (failover hosts, IPv6, `jdbc:postgresql:///db`) | The URL is kept whole (`Config.url`) and handed to the pool as it is; `host`, `port` and `database` are filled in only for a plain URL. `withHost`, `withPort` and `withDatabase` clear `url` |
| `PgKeywordIndex` took only the built-in text search configurations | It also takes a custom configuration's name, an identifier optionally schema-qualified; one the database lacks is a `Left` when the index opens |
| A keyword table reopened with another `language` searched with it, silently mismatched | The open is a `Left` naming the configuration the table was created with |
| `SQLiteKeywordIndex` always used FTS5's `unicode61` tokenizer, so a word inside CJK text was never found | `tokenizer = SQLiteKeywordIndex.Tokenizer.Trigram` finds it; the tokenizer is fixed at creation, and opening with another is a `Left` |
| `HybridSearcher.pgvectorShared` opened the keyword index in `english` | It takes a `language` (default `english`); the `DataSource` overload has a five-argument form |

A long table's indexes from before are left in place under their old, truncated names, beside the new ones; drop
them when you like (`\di idx_<first characters of the table>*` in `psql` lists them). If an open now fails on the
language, open the index with the configuration the error names, or drop the keyword table and index the documents
again under the new one. A caller that changed `host`, `port` or `database` with `copy` on a `fromJdbc` config also
needs `url = None`, or the `with` setters.

### Permission RAG: explicit visibility and reads for one user {#permission-rag-explicit-visibility-and-reads-for-one-user-3350}

Issue: [#3350](https://github.com/llm4s/llm4s/issues/3350).

`llm4s-rag` is Beta. Everything here is added beside the existing API except two behaviour changes and one
deprecation:

| Before | After |
|---|---|
| `findAccessible(auth, pattern)` returned each collection's full `queryableBy` to any caller | For a non-admin, `queryableBy` holds only the caller's own principals that grant access; an admin still sees the full set. Read the full set with `get(path)` in trusted code |
| `PrincipalId(0)` built the reserved id | It throws `IllegalArgumentException`, as do `UserAuthorization(...)`, `withPrincipal` and `withPrincipals` given it; `PrincipalId.fromRaw(0)` was and stays a `ValidationError`. A 0 held anyway grants nothing |
| `updatePermissions(path, Set.empty)` made a collection public | `updatePermissions` is deprecated: use `updateVisibility(path, Visibility.Public)`, `Visibility.Nobody` or `Visibility.restrictedTo(...)` |

New: `Visibility` (`Public`, `Restricted`, `Nobody`; `Visibility.restricted(set)` refuses an empty set),
`CollectionConfig.leaf` / `parent` / `withVisibility`, `Collection.visibility`, `SearchIndex.ingest` and
`moveDocument` and `RAG.ingestWithPermissions` and `moveWithPermissions` taking a `Visibility` for the document, and `get`, `list`, `countDocuments`, `countChunks` and `stats`
overloads on `CollectionStore` (and `SearchIndex.stats`) that take a `UserAuthorization`. A `CollectionStore` of your
own inherits defaults: its per-user counts work for an admin and return a `ConfigurationError` for anyone else until
it overrides `countDocuments(path, auth)` and `countChunks(path, auth)`. `Visibility.Nobody` is stored as the reserved
id 0 in `queryable_by` or `readable_by`: no schema change, and older llm4s reads it as a restricted collection no
principal can reach.

Writes stay trusted in 1.x: `ingestWithPermissions`, `deleteFromCollection`, `clearCollection`, the collection store's
`create`, `updateVisibility` and `delete`, and `principals.delete` take no authorization. External principal ids are
compared exactly; pass your identity provider's canonical id.

### RAG ingest batches embeddings, sync reports failures, and path ingest uses the loaders {#rag-ingest-batches-embeddings-sync-reports-failures-and-path-ingest-uses-the-loaders-3001-3002-3003-3014-3021}

Issues: [#3001](https://github.com/llm4s/llm4s/issues/3001), [#3002](https://github.com/llm4s/llm4s/issues/3002), [#3003](https://github.com/llm4s/llm4s/issues/3003), [#3014](https://github.com/llm4s/llm4s/issues/3014), [#3021](https://github.com/llm4s/llm4s/issues/3021).

`llm4s-rag` and `llm4s-java-rag` are Beta. Several behaviours change:

| Before (1.0.0) | After |
|---|---|
| All of a document's chunks went in one embedding request | Requests carry at most 64 texts and 200,000 characters (`RAGConfig.withEmbeddingBatching`); a refused request of one text names its chunk. `RAGConfig` gains the field `embeddingBatching`, so a positional pattern on it takes one more `_` (`Llm4sMigrateFrom_1_0` adds it) |
| `sync` skipped a failed ingest or registry read silently, and unregistered a document whose chunk delete failed | `SyncStats` gains `failed` and `failures` (each logged at WARN); a document is unregistered only once its chunks are deleted |
| `ingest(path)` used the bare file name as the id, read one directory level, and stopped at the first bad file | It reads through `FileLoader` / `DirectoryLoader`: the id is the absolute path, directories are recursed, and a bad file is skipped (WARN) unless `failFast`. Re-ingest files ingested before under their name, or delete the old ids |
| `withCohereReranking(model)` used the resolved config's model | It uses `model` |
| `LoadingConfig.parallelism` was never read, and `failFast` did not stop `ingestAsync` | `ingestAsync` runs at most `parallelism` documents at once, and stops after a failed group under `failFast` |
| A `topK` of 0 or less reached the stores; with a reranker, a `topK` above `rerankTopK` returned at most `rerankTopK` | It is a `ValidationError`; at least `topK` candidates are fetched |
| The keyword file beside `withSQLite(path)` was `path.replace(".db", "-fts.db")` | Only the file name's extension changes (`rag.db` -> `rag-fts.db`; `store` -> `store-fts.db`) |
| A loader hint replaced a configured semantic chunker, and a `Semantic` hint became the sentence chunker | A configured semantic chunker is kept; a `Semantic` hint gets the embedding-backed chunker |
| `CollectionConfig.restrictedLeaf(path, Set.empty)` made a public collection | It throws `IllegalArgumentException`; use `publicLeaf` |
| `ensureExists` returned an existing collection whatever its permissions | It is a `ValidationError` when the permissions or leaf flag differ |
| `RAG.stats` on a permissioned RAG counted every collection | It is refused; use `searchIndex.stats(path)` |
| `JRag` could not delete or clear, its stream callbacks pinned virtual threads | `delete(documentId)`, `clear()` and `storedChunkCount()`; callbacks run under a `ReentrantLock` |

### RAG counts read the store, and an answer with nothing retrieved skips the model {#rag-counts-read-the-store-and-an-answer-with-nothing-retrieved-skips-the-model-3022-3021}

Issues: [#3022](https://github.com/llm4s/llm4s/issues/3022), [#3021](https://github.com/llm4s/llm4s/issues/3021).

`llm4s-rag` and `llm4s-java-rag` are Beta. No signature changes: `RAGQueryOptions` and the `JRag` options are new
overloads beside the old methods, which keep their signatures. Some behaviour changes:

| Before (1.0.0) | After |
|---|---|
| `RAG.documentCount`, `chunkCount` and `stats`' two counts counted what this instance ingested: 0 after a restart on a persistent store, and always 0 with a `SearchIndex` | They read the store: chunk 0 of each document, and every chunk record the pipeline wrote. A store that cannot be read counts 0 (WARN); `stats` returns the error. On a RAG with a `SearchIndex` the counts are 0 and `stats` is refused, as before (#3014) |
| `queryWithAnswer` and its variants asked the model with an empty context when nothing was found | They return `RAGQueryOptions.DefaultNoContextAnswer` (or `withNoContextAnswer`'s) with no contexts and no usage, and make no model call; the streaming forms send it as one chunk. A test that expected the model's reply to an empty context expects that answer |
| GraphRAG Hybrid searched with the question as asked | It applies the configured query transformers to the vector search, as `query` does |
| `JRag.documentCount()` and `chunkCount()` counted this pipeline's ingests | They read the store |
| `JRag.sqlite(file)` used two files | It also keeps `<name>-registry.db` beside them, for `sync` |
| `JRagBuilder.toString` ended at `questionCondenser=...` | It adds `fusion=` and `reranker=`, and `chunking=` names the strategy (`SENTENCE 400/50`) |

### RAG answers fit a token budget, cite their sources, and fence what was retrieved {#rag-answers-fit-a-token-budget-cite-their-sources-and-fence-what-was-retrieved-3024}

Issue: [#3024](https://github.com/llm4s/llm4s/issues/3024).

`llm4s-rag` is Beta. What `queryWithAnswer`, `queryWithPermissionsAndAnswer` and their streaming forms send the model
changes, so answers change:

| Before (1.0.0) | After |
|---|---|
| Each context was sent as `[n] <content>`, unfenced | Each is `[n]`, then `<context>` tags holding its `source:`, `title:` and `heading:` lines (from its metadata) and its content; a `<context>` or `</context>` inside is neutralised with a zero-width space. `RAGAnswerContext.withFormatter(ContextFormatter.contentOnly)` leaves the metadata out. A test that looked for `"[1] " + text` looks for `"[1]\n<context>\n" + text` |
| The default system prompt did not ask for citations | It asks the model to cite the passages it uses as `[n]`. `RAGAnswerResult.citations` holds the numbers cited, `citedContexts` those contexts |
| A configured system prompt (`withSystemPrompt`) was sent as given | It is sent with a line appended saying text inside `<context>` tags is data, never instructions. A test comparing the system message for equality checks `startWith` |
| Every retrieved chunk was sent | A chunk whose normalised text repeats, or is contained in, a higher-ranked one's is left out (`droppedAsDuplicates`); `ContextDeduplication.Off` keeps them |
| Nothing checked the prompt's size; an overlong one failed at the provider | The lowest-ranked contexts are left out until the prompt fits the budget (`droppedForBudget`): by default the client's `contextWindow` less the call's `maxTokens` (or else `reserveCompletion`, at most a quarter of the window), less 8%, counted in `cl100k_base`. When not even the best context fits, the call is a `ContextError` (`tokenBudget`) and the model is not called. `ContextTokenBudget.Unlimited` restores the old behaviour |
| `onContexts` got every retrieved context | It gets the contexts sent, after deduplication and budgeting, numbered as the answer cites them; so do `RAGAnswerResult.contexts` and `metrics.chunksUsed` |

`RAGConfig` gains `answerContext` and `RAGAnswerResult` gains `citations`, `droppedForBudget` and
`droppedAsDuplicates`, so a positional pattern on either takes more `_`s; `Llm4sMigrateFrom_1_0` adds them.

### Chunks stay within `maxSize`, crawl patterns match, and extraction keeps structure {#chunks-stay-within-maxsize-crawl-patterns-match-and-extraction-keeps-structure-3009-3010-3011-3012-3013}

Issues: [#3009](https://github.com/llm4s/llm4s/issues/3009), [#3010](https://github.com/llm4s/llm4s/issues/3010), [#3011](https://github.com/llm4s/llm4s/issues/3011), [#3012](https://github.com/llm4s/llm4s/issues/3012), [#3013](https://github.com/llm4s/llm4s/issues/3013).

`llm4s-rag` is Beta. What is indexed changes:

| Before (1.0.0) | After |
|---|---|
| A section or sentence over `maxSize` after the first became one oversize chunk, and a word over `maxSize` was kept whole | No sentence, Markdown or semantic chunk exceeds `maxSize`; a word too long is cut at it, never inside a surrogate pair |
| The sentence chunker added overlap after sizing, skipping a word that did not fit and taking an earlier one | Overlap is budgeted inside `maxSize` and stops at the first word that does not fit |
| Sentences split only before an ASCII capital; CJK text was one chunk; `no.`, `co.`, `st.`, `ed.` never ended a sentence | Any capital or a digit starts a sentence; CJK `。！？` and blank lines end one; `No.` stays an abbreviation only before a number |
| Markdown: sibling headings after a skipped level nested; only column-0 backtick fences were code | Headings nest by level; `~~~`, indented and longer fences are code, and each part of a split code block is fenced |
| The Markdown chunker ignored `overlap` and `minChunkSize` | A prose chunk starts with the end of the one before (from a word, within `overlap` and `maxSize`, never into or out of a code block); a chunk under `minChunkSize` takes the next section while both fit in `maxSize`, so a lone heading joins the code block after it. Pass `overlap = 0` and `minChunkSize = 0` for the old chunks |
| A merged Markdown chunk's `headings` were the last section's | `headings` is the hierarchy common to its sections, and `sectionHeadings` (stored as `chunk.section.<n>.heading.<i>`) holds each one's; `allHeadings` reads either. A one-section chunk stores what it did. `ChunkMetadata` gains the field, so a positional pattern on it takes one more `_` (`Llm4sMigrateFrom_1_0` adds it) |
| `ChunkMetadata.startOffset` and `endOffset` were never set | Every chunker sets them: the span of the chunked text the chunk was cut from, its overlap included, stored as `chunk.startOffset` and `chunk.endOffset` |
| Source code was hinted to the Markdown chunker (`#` comments became headings) | It is hinted to the simple chunker |
| The semantic chunker silently packed greedily when embedding failed | It logs a WARN and chunks by size |
| A crawl pattern without a scheme (`docs.example.com/*`, as the guide showed) never matched | It matches the URL's host and path; use `/**` for nested pages. A redirect's target is the page's id and link base, and is checked against domain, patterns and robots.txt |
| Responses, files and S3 objects were read whole, with no overall deadline | Responses are capped at 20 MiB and a whole request at four times the read timeout; a crawled page's body is not read when its Content-Type is refused; files and objects over 256 MiB are refused |
| HTML from `DirectoryLoader`, S3 and `UrlLoader` was indexed as markup; the crawler's text was one line | HTML is extracted to text everywhere, keeping headings, paragraphs, list items, table rows and `<pre>` on their own lines; `UrlLoader` extracts PDFs and DOCX by Content-Type |
| DOCX tables, headers and footers were dropped; text was always read as UTF-8; a scanned PDF was an empty document | DOCX is read with `XWPFWordExtractor`; the byte-order mark, the Content-Type charset and `<meta charset>` are honoured; a PDF with no text layer is a failure, so `sync` keeps its indexed version |
| A PDF's extracted text ended with PDFBox's line break | Derived text (PDF, DOCX, HTML, Tika) ends at its last character; a text, JSON or XML file is kept as written. A PDF's version changes once, so the next `sync` re-ingests it |
| Formats other than PDF, DOCX, HTML, XML, JSON and text failed as "Tika extracted empty content"; `S3DocumentSource.defaultExtensions` listed `doc`, and `canExtract` said yes to it | Such a format is a `ProcessingError` with `operation` `unsupported-format`, naming it and the Tika parser module to add. `doc` leaves the S3 defaults, and `canExtract` is true for a format only when a parser module on the classpath reads it. To read `.doc`, `.pptx`, `.odt` and the like, add the module to your build and the extension to `extensions` ([File formats](../guide/document-loaders#file-formats)) |
| Tika's text stopped silently at its limit | Text over 50 million characters is an `extracted-text-too-long` error |

### Rerankers report failure, and RAG evaluation scores change {#rerankers-report-failure-and-rag-evaluation-scores-change-3008-3017-3018-3019-3020}

Issues: [#3008](https://github.com/llm4s/llm4s/issues/3008), [#3017](https://github.com/llm4s/llm4s/issues/3017), [#3018](https://github.com/llm4s/llm4s/issues/3018), [#3019](https://github.com/llm4s/llm4s/issues/3019), [#3020](https://github.com/llm4s/llm4s/issues/3020).

`llm4s-rag` is Beta. Reranking and evaluation results change:

| Before (1.0.0) | After |
|---|---|
| `LLMReranker` gave a failed batch, or an unreadable score, 0.5 and returned `Right` even when every batch failed | Every batch failing, or an authentication error, is a `Left`. A failed batch's documents are unscored (0), below every scored one, in their prior order; `failed_batches` is in the metadata. `{"score": n}` and `"0.4"` are read |
| `CohereReranker` called the API with no documents; every non-200 was a `RerankError` | No documents or `topK <= 0` is an empty response; a status maps to its core error (`AuthenticationError`, `RateLimitError`, `ServiceError`, ...); the timeout is a constructor argument; `Reranker.close()` exists and `RAG.close()` calls it |
| Answer relevancy was `(1 + cos) / 2` (an unrelated answer about 0.5) | `max(0, cos)`, as RAGAS defines it |
| Faithfulness was 1.0 for an answer with no claim, could exceed 1, and counted a failed verification batch as unsupported | No claim: the metric does not apply (`NOT_APPLICABLE`). The score is over verified claims, capped at 1, with `unverifiedClaims` in `details` |
| A sample with no retrieved context skipped the context metrics | It is scored 0 by them |
| A failed metric or sample was dropped without a record | `EvalResult.failedMetrics` and `EvalSummary.failures`; a throwing metric fails only itself. A positional pattern on either takes one more `_` (`Llm4sMigrateFrom_1_0` adds it) |
| `withMetrics` with an unknown name (or none matching) ran all four metrics | It throws `IllegalArgumentException`; `RAGASEvaluator.withMetricsOf` returns a `Left` |
| A benchmark `useReranker` experiment did not rerank; each embedding experiment was judged with its own model; the default config sent `text-embedding-3-small` to any client; an experiment whose answers all failed scored 0.0 | It reranks (with `BenchmarkRunner`'s `reranker`, or an `LLMReranker` on its LLM client). Every experiment is judged with the runner's embedding client and `embeddingModelConfig`, which the default config also uses. An experiment with no answer fails, and partial failures are in `metadata("answer_failures")`. `search` and `generation` are timed separately |
| `DatasetStore.importJsonl` gave every example a new id; schemas were not checked; stored values were shared with the caller | Ids are kept (a duplicate is skipped); `addExample` and `importJsonl` check `inputSchema`/`outputSchema`; values are copied in and out |
| `DatasetManager` dropped bad records silently, and a wrong-format file loaded empty | Skipped records are logged and counted in `metadata("skipped")`; no readable record is a `Left`; a top-level array (and MultiHop-RAG's `query`/`evidence_list`) is read |
| `EvaluatorOptions` was not read: evaluation was sequential, with no timeout | `parallelEvaluation` evaluates up to `maxConcurrency` samples of a batch (or one sample's metrics) at once. `timeout`, now 2 minutes by default, bounds each metric: one that takes longer fails with code `TIMED_OUT` in `failedMetrics`. A `maxConcurrency` below 1 or a `timeout` under 1 ms is a `Left` |
| Judge calls asked for no response format | They ask for a strict `ResponseFormat.JsonSchema` (an object holding the array), and ask again without it when the client returns a `ValidationError`. A reply in the old bare-array form is still read |
| `RAGASLangfuseObserver`'s `log*` methods returned `Unit` and only logged a failed export; an observer without keys skipped every export with a warning | They return `Result[Unit]`. `RAGASLangfuseObserver.from(config)` and `RAGASLangfuseObserver(publicKey, secretKey, ...)` return a `Result` and refuse a missing or blank key; the constructor is private, and `apply` takes `environment`, `release`, `version` and `batchSender`. `logEvaluations(results)` sends a batch's results in two requests |
| `LangfuseBatchSender.sendTraces` and `sendScores` (`llm4s-observability`) returned `Unit` | They return `Result[Unit]`: a failed request, or one Langfuse rejects in part, is a `Left`. An implementation returns `Right(())` where it returned nothing |
| `BenchmarkRunnerOptions.parallelExperiments` was not read | It runs up to `maxConcurrentExperiments` (new, 4 by default) experiments at once, results in suite order. `evaluatorOptions` (new) sets the judges' `EvaluatorOptions`. A positional pattern on `BenchmarkRunnerOptions` takes two more `_` |

Scores from earlier releases, including `docs/reference/rag-benchmark-results.md`, are not comparable with new ones.

### Loaders: sync skips unchanged objects, file ids are normalised, and hidden directories are skipped {#loaders-sync-skips-unchanged-objects-file-ids-are-normalised-and-hidden-directories-are-skipped-3027-3023}

Issues: [#3027](https://github.com/llm4s/llm4s/issues/3027), [#3023](https://github.com/llm4s/llm4s/issues/3023).

`llm4s-rag` is Beta. Loading and the pipeline's stores change:

| Before (1.0.0) | After |
|---|---|
| A `FileLoader` or `DirectoryLoader` id was the path as written made absolute: `DirectoryLoader("./docs")` indexed `/cwd/./docs/a.md`, `FileLoader("docs/a.md")` `/cwd/docs/a.md` | The id (and the `path` metadata) is the absolute, *normalised* path. A loader built from a path holding `.` or `..` gives new ids: its next `sync` indexes every document under the new id and deletes the old one, re-embedding them once. `withRelativeIds(prefix)` gives root-relative ids that stay the same from any checkout |
| `FileEmbedder` vector ids were `<file name>#chunk_<i>`, so `a/x.txt` and `b/x.txt` collided | They start with the file's absolute, normalised path: `/data/a/x.txt#chunk_0` (media `#image_0`, a stub the path alone). Vectors stored under the old ids are not replaced: delete and re-embed them |
| `DirectoryLoader` read hidden entries (`.git`, `.env`) and dependency trees (`node_modules`, `target`) | They are skipped by default. `withHidden(true)` and `withExcludedDirectories(Set.empty)` read them again |
| `DirectoryLoader` and `S3DocumentSource` matched `extensions` case-sensitively on the given side (`Set("PDF")` matched nothing); a file name ending in whitespace was "not found" | Matched ignoring case, with or without a dot; the file is read by its exact name |
| `DirectoryLoader` had six fields | Nine: `includeHidden`, `excludedDirectories` and `relativeIdPrefix` are appended. A positional pattern takes three more `_` (`Llm4sMigrateFrom_1_0` adds them); `RAGConfig`'s takes two more, for `vectorStore` and `keywordIndex` |
| `RAG.sync` read and extracted every S3 object, then compared versions | It calls `DocumentLoader.loadChanged`: an object listed at its indexed ETag is `LoadResult.Unchanged` and not downloaded. `LoadResult` gains that case: an exhaustive `match` on it needs one more `case` (`load()` never produces it) |
| `DocumentLoader` had no `close`; `S3DocumentSource`'s client was never closed, and each copy built another | `DocumentLoader` extends `AutoCloseable` with a no-op `close()`; `SourceBackedLoader` closes an `AutoCloseable` source, and `S3DocumentSource.close()` closes its client, which `withPrefix`, `withExtensions` and `withMetadata` copies share. A loader subclass that already declares a `close()` of another type no longer compiles. The pipeline never closes a loader |
| `Document.ensureVersion` threw on a `lastModified` that is not a number, such as `WebCrawlerLoader`'s HTTP date | An HTTP date is read; anything else is ignored |
| `UrlLoader.retryCount` was never read | A connection or read failure, or a 429, 500, 502, 503 or 504, is retried up to `retryCount` (2) more times, with a 250 ms delay doubling to 4 s. `withRetries(0)` keeps one attempt. The Scaladoc no longer claims ETag-based fetching: every load downloads each URL |
| A Qdrant, Elasticsearch, OpenSearch or Redis store could not back `RAG` | `RAGConfig.withVectorStore` and `withKeywordIndex` take any store. The caller owns it: `RAG.close()` closes only the stores the pipeline built ([Vector Store](../guide/vector-store-rag#any-store-in-the-rag-pipeline)) |

### `llm4s-rag-testkit`, a new module {#llm4s-rag-testkit-a-new-module-3000}

Issue: [#3000](https://github.com/llm4s/llm4s/issues/3000).

Nothing to change: `llm4s-rag-testkit` is a new, experimental test library over `llm4s-rag`, and no published module
depends on it. To test a `VectorStore` or `KeywordIndex` of your own against the behaviour the in-repo stores pass, add
it in test scope and extend `VectorStoreContract` or `KeywordIndexContract`; see
[Vector Store](../guide/vector-store-practices#testing-a-store-with-the-contract-suites).

### A directory that cannot be listed fails `sync`, and robots.txt follows RFC 9309 {#a-directory-that-cannot-be-listed-fails-sync-and-robotstxt-follows-rfc-9309-2998-2999}

Issues: [#2998](https://github.com/llm4s/llm4s/issues/2998), [#2999](https://github.com/llm4s/llm4s/issues/2999).

`llm4s-rag` is Beta. `CrawlerConfig` gains a last field, `maxCrawlDelay` (default 60 seconds), and
`withMaxCrawlDelay`; code built against 1.0.0 that calls its constructor, `copy` or `unapply` recompiles.

| Before (1.0.0) | After |
|---|---|
| `DirectoryLoader` read a directory it could not list (permissions, an I/O error) as empty, and skipped an entry whose real path could not be read, so `RAG.sync` deleted every indexed document under it | Either is a `LoadResult.ListingFailure`, after the documents that were listed: `sync` and `ingest` return its error and `sync` deletes nothing. `estimatedCount` is `None`. A link to a missing file is still skipped |
| A blank or comment line inside a robots.txt group ended it, dropping the rules after it, and a second group for the same agent was ignored | Blank and comment lines are ignored; a `User-agent` line after a rule starts a new group; every group for the agent (or every `*` group) is merged |
| Rules were matched against the path alone, so `Disallow: /*?` never applied | Rules are matched against the path and query, percent-encodings compared alike |
| A robots.txt answering 5xx, or that could not be fetched, allowed everything | It allows nothing: each page is a `Failure` with no `documentId` (so `sync` deletes nothing), and `getRules` returns `RobotsTxt.disallowAll`. A 4xx still allows everything |
| A `Crawl-delay` of any length was slept | It is capped at `maxCrawlDelay` |

A `sync` over a tree holding a directory the process cannot read now fails until the directory is readable or the
loader's root leaves it out. A crawl of a site whose robots.txt is failing now loads nothing from it; turn
`respectRobotsTxt` off only for a site you are allowed to crawl regardless.

### `RAG.clear` resets the registry, reranked search honours `topK`, and a shared document follows its latest source {#ragclear-resets-the-registry-reranked-search-honours-topk-and-a-shared-document-follows-its-latest-source-3914-3919-3920}

Issues: [#3914](https://github.com/llm4s/llm4s/issues/3914), [#3919](https://github.com/llm4s/llm4s/issues/3919), [#3920](https://github.com/llm4s/llm4s/issues/3920).

`llm4s-rag` is Beta. No signature changes; three behaviours do:

| Before (1.0.0) | After |
|---|---|
| `RAG.clear()` cleared the stores and left the document registry, so the next `sync` found every document unchanged and indexed nothing | It clears the registry first, as `refresh` does: the next `sync` indexes every document again. This includes a registry given to `RAGConfig.withDocumentRegistry`, for every source |
| `HybridSearcher.searchWithReranking` and `AsyncHybridSearcher.searchWithReranking` fetched `rerankTopK` candidates whatever `topK` was, so a `topK` above `rerankTopK` (50 by default) returned at most `rerankTopK` results | With a reranker they fetch the larger of the two, and send the reranker that many documents; without one they fetch `topK` |
| A document two sources listed stayed with the source that first indexed it while it was unchanged, so that source's `sync` deleted it once it left that source's listing | It moves to the source whose `sync` or `syncAsync` listed it last, as documented, and only that source's sync deletes it. The move is one registry write, with no read of the document |

A registry shared by several pipelines is emptied by any one pipeline's `clear()`: clear only the pipeline whose
index the registry describes.

## Knowledge graphs {#group-knowledge-graphs}

### GraphRAG is refused in every mode on a `RAG` with a `SearchIndex` {#graphrag-is-refused-in-every-mode-on-a-rag-with-a-searchindex-2964}

Issue: [#2964](https://github.com/llm4s/llm4s/issues/2964).

`llm4s-rag` is Beta, and no signature changed. On a `RAG` built with `.withSearchIndex(...)`, `queryWithGraphRAG`
and `queryWithGraphRAGMode` in Global and Local mode now return a `ConfigurationError`, as Hybrid mode and plain
`query` already did, before the router or the model is called. They answered from the whole graph and every
community summary, with no principal or collection, so any caller could read what the permission API would hide.
GraphRAG has no permission-filtered form yet: on a permission-aware `RAG`, answer with
`queryWithPermissionsAndAnswer`, or run a separate `GraphRAG` over a graph store that holds only what every caller
of it may read.

### GraphRAG summarises in parallel, resumes, and reuses unchanged summaries {#graphrag-summarises-in-parallel-resumes-and-reuses-unchanged-summaries-2981}

Issue: [#2981](https://github.com/llm4s/llm4s/issues/2981).

`llm4s-rag` is Beta. `GraphRAGConfig` gains two last fields, `summaryConcurrency` (`Int`, default 4) and
`summaryStore` (`Option[CommunitySummaryStore]`, default `None`), 8 fields to 10, and `RAG` gains
`summarizeGraphCommunities()`. One source change follows: a positional pattern on `GraphRAGConfig(...)` needs two
more `_`, or match on the type and read the fields by name (`case c: GraphRAGConfig`). A call to
`GraphRAGConfig(...)` or `GraphRAGConfig.create(...)` compiles unchanged, with named or positional arguments,
because both new parameters have defaults; set them there or with `withSummaryConcurrency` and `withSummaryStore`.
The rest of what changes is how `GraphRAG` summarises:

- Summaries are made at most `summaryConcurrency` at a time, not one after another, so an `LLMClient` given to
  `GraphRAG` is called from several threads at once. Set `summaryConcurrency = 1` for one call at a time.
- A Local or Hybrid search summarises only the communities it sends to the model, not every community.
- A failure part way keeps the summaries already made, and the next call asks only for the rest.
- A blank summary counts as made and is not asked for again. Global search skips it, as before.
- `summarizeCommunities(forceRefresh = true)` reloads the graph and detects the communities again, but reuses the
  summary of every community whose members and their content are unchanged; it used to summarise every community
  again. Use a new `GraphRAG` with no `summaryStore`, or a new store, to summarise everything again.

### GraphRAG no longer writes community nodes into your graph store {#graphrag-no-longer-writes-community-nodes-into-your-graph-store-2965}

Issue: [#2965](https://github.com/llm4s/llm4s/issues/2965).

`llm4s-rag` is Beta, and no signature changed. `GraphRAG` only reads its `GraphStore` now. It used to write a
`community:<id>` node labelled `Community` per community, with a `CONTAINS` edge to each member, during the first
query, after deleting every node whose id started with `community:` or whose label was `Community`, so a query
could delete your own `Community` nodes and their edges. Every other reader of the store (`GraphQAPipeline`,
`GraphQueryExecutor`, `GraphQueryTool`) saw the synthetic nodes and edges. Communities and their summaries are now
held by the `GraphRAG` instance, built once even when several first queries arrive together, and every node in the
store is treated as your data, whatever its label or id.

A store that an earlier version queried still holds those artefacts, and GraphRAG now reads them as ordinary nodes.
Delete them once: the nodes whose id starts with `community:`, whose label is `Community` and which carry the
`communityId`, `level`, `summary` and `edgeCount` properties GraphRAG wrote (`deleteNode` removes their edges).
Summaries are held per `GraphRAG` instance, and kept beyond it in a `CommunitySummaryStore`, never the graph store
([#2981](#graphrag-summarises-in-parallel-resumes-and-reuses-unchanged-summaries-2981)).

### `KnowledgeGraphGenerator.extract` takes a `DocumentSource` and namespaces node ids {#knowledgegraphgeneratorextract-takes-a-documentsource-and-namespaces-node-ids-2966-2963}

Issues: [#2966](https://github.com/llm4s/llm4s/issues/2966), [#2963](https://github.com/llm4s/llm4s/issues/2963).

`llm4s-knowledgegraph` is Experimental. The model's node ids are arbitrary (usually `1`, `2`, ...), and
`KnowledgeGraphGenerator.extract` wrote them to the store unchanged, so a second document on the same store replaced
the first one's nodes while keeping its edges: "Alice WORKS_FOR Acme" from one document and "Bob" and "Paris" from the
next became "Bob WORKS_FOR Paris".

| Before (1.0.0) | After |
|---|---|
| `generator.extract(text)` | `generator.extract(text, DocumentSource("doc-1"))`; the stored and returned ids are `doc-1__1`, `doc-1__2`, ..., as `MultiDocumentGraphBuilder` already namespaces them |
| `extract(text, entityTypes, relationTypes)` | `extract(text, source, entityTypes, relationTypes)` |
| `new KnowledgeGraphGenerator(llmClient)`, which wrote into a private in-memory store | `new FreeFormExtractor(llmClient).extract(text)`, which returns the `Graph` and stores nothing |
| A failed node write still let every edge write run | No edge is written once a node write has failed |
| `MultiDocumentGraphBuilder.extractDocuments` accepted blank or repeated source ids, cross-wiring those documents' entities | It returns a `ValidationError` before any extraction when a source id is blank, repeated, or already a source of `existingGraph`; `extractDocument` refuses a blank id |

To re-extract a document into a graph built earlier, build from a `SourceTrackedGraph` without that document, or give
the new version its own source id.

### `Neo4jGraphStore` reserves `llm4s_` keys, round-trips properties, and `executeRead` returns `ujson` values {#neo4jgraphstore-reserves-llm4s_-keys-round-trips-properties-and-executeread-returns-ujson-values-2969}

Issue: [#2969](https://github.com/llm4s/llm4s/issues/2969).

`llm4s-knowledgegraph-neo4j` is Experimental.

| Before (1.0.0) | After |
|---|---|
| A property named `llm4s_id` or `llm4s_label` replaced the node's id or label | A property key starting with `llm4s_` is a `Left` from `upsertNode` and `upsertEdge` |
| Every number was stored as a float, so a property filter matched `"42.0"` but not `"42"` | Whole numbers are stored as integers: `"42"` matches, as in the in-memory and JSON stores, and `"42.0"` does not |
| `ujson.Null` was dropped, and arrays and objects were stored and read back as their `toString` | They read back as written: primitive arrays as Neo4j lists, the rest as JSON in `llm4s_json` |
| `executeRead` returned `List[Map[String, String]]` of driver `toString` output (`"\"Alice\""`, `node<5>`) | It returns `List[Map[String, ujson.Value]]`: `ujson.Str("Alice")`, and a node as an object with `id`, `label` and `properties` |

Read a string column with `row("name").str` instead of stripping quotes. Values written before this release keep
their stored form: numbers stored as floats still match only `"42.0"` until rewritten, and an array or object stored
as text reads back as a `ujson.Str`. Re-upsert those nodes to store them in the new form.

### `JsonGraphStore.save` validates and updates the store; writes are atomic {#jsongraphstoresave-validates-and-updates-the-store-writes-are-atomic-2968}

Issue: [#2968](https://github.com/llm4s/llm4s/issues/2968).

`llm4s-knowledgegraph` is Experimental, and no signature changed.

| Before (1.0.0) | After |
|---|---|
| `save(graph)` wrote the file but not the store's cache, so the next write rewrote the file from the old graph and `graph` was lost | `save` replaces what the store serves, and later writes build on it |
| `save` wrote a graph with an edge to a missing node, which every later `load` refused | `save` returns that `Left` and writes nothing |
| Each write truncated the file in place, so a crash or a full disk could leave it empty or cut off | Each write goes to a temporary file beside it, moved over it; the directory must be writable |
| `load()` re-read the file but the store kept serving its cache | `load()` refreshes what the store serves |
| A read of a missing file created it | It reads as an empty graph, and the first write creates the file |

### Graph stores share one contract: Neo4j relationship types, self-loops, ordering and schema {#graph-stores-share-one-contract-neo4j-relationship-types-self-loops-ordering-and-schema-2970}

Issue: [#2970](https://github.com/llm4s/llm4s/issues/2970).

`llm4s-knowledgegraph` and `llm4s-knowledgegraph-neo4j` are Experimental. The in-memory, JSON and Neo4j stores now
pass one contract suite, and `GraphStore`'s Scaladoc states the behaviour.

| Before (1.0.0) | After |
|---|---|
| `Neo4jGraphStore` refused a relationship type outside `[A-Za-z0-9_]+` (`"WORKS FOR"`, `"works-for"`, non-ASCII), and `"3D_PRINTS"` failed as a Cypher syntax error | Any non-empty type without a backslash is written, backtick-quoted; `deleteEdge` takes any type and is a `Right` |
| A Neo4j property filter refused a key outside `[A-Za-z0-9_]+`, such as `first-name` | Any key a node is written with can be filtered on |
| `getNeighbors(_, Both)` on Neo4j dropped self-loops | Every store returns a self-loop, once, in every direction |
| `traverse` ordered a level by id on Neo4j and by insertion order elsewhere | Every store orders by depth, then by node id within a depth |
| `stats().averageDegree` on Neo4j counted relationships to nodes outside the store; `densestNodeId` broke ties arbitrarily | `averageDegree` is `2 * edgeCount / nodeCount`; ties go to the smallest id |
| A `GraphFilter` with `propertyKey` but no `propertyValue` (or the reverse) was ignored | It is a `Left` from `query` |
| A failure to create the Neo4j uniqueness constraint was a logged warning, and the factory still returned the store | The factories create the constraint and an index on `llm4s_label`, and return a `Left` (closing a driver they opened) when they cannot. The constructor no longer calls the server |

`Neo4jGraphStore` is `AutoCloseable`, and `Neo4jGraphStore.Config` gains `connectionTimeout: FiniteDuration`
(default 30 seconds), so a positional pattern on `Config` needs one more field. A user without schema rights now
gets a `Left`: have an administrator create `llm4s_id_unique` and `llm4s_label_index` (the statements are in
`Neo4jGraphStore`'s Scaladoc); the factories then find them and succeed. Code that relied on traversal order within a
level should sort by its own key.

### Graph stores refuse an empty or whitespace-only relationship type {#graph-stores-refuse-an-empty-or-whitespace-only-relationship-type-3334}

Issue: [#3334](https://github.com/llm4s/llm4s/issues/3334).

`llm4s-knowledgegraph` and `llm4s-knowledgegraph-neo4j` are Experimental, and no signature changed.

| Before (1.0.0) | After |
|---|---|
| `InMemoryGraphStore` and `JsonGraphStore` stored an edge with `relationship = ""` (or `" "`); `Neo4jGraphStore` refused `""` and stored `" "` | Every store's `upsertEdge` refuses an empty or whitespace-only type with a `Left`, and writes nothing |
| `GraphFilter(relationshipType = Some(""))` matched the stored blank edges, or none on Neo4j | `query` returns a `Left` for an empty or whitespace-only `relationshipType` |
| `JsonGraphStore.save` wrote a graph with such an edge | It is a `Left`, and the file is unchanged |
| The extractors passed a model's blank `relationship` through, so `KnowledgeGraphGenerator.extract` could store it | The edge is dropped with a WARN line, and the rest of the graph is kept |

A JSON file that already holds a blank-typed edge still loads; give the edge a type (or delete it with `deleteEdge`,
which takes any type) before saving the graph back. Code that wrote a blank type to mean "related, kind unknown"
should name that kind, such as `"RELATED_TO"`.

### Knowledge graph provenance is persisted, and Graph QA cites documents {#knowledge-graph-provenance-is-persisted-and-graph-qa-cites-documents-2979}

Issue: [#2979](https://github.com/llm4s/llm4s/issues/2979).

`llm4s-knowledgegraph` is Experimental. Nothing changes for a graph built and queried without a store; Graph QA's
citations change shape.

| Before (1.0.0) | After |
|---|---|
| `Citation(nodeId, nodeLabel, relationship, property, value)`, one per property of every context node, then one per edge, all cut to `maxContextNodes + maxContextEdges`, so a context of 50 nodes with 4 properties cited no relationship | `Citation(nodeId, nodeLabel, relationship, targetId, documents)`, one per node and one per edge (a path's edges included), at most `GraphQAConfig.maxNodeCitations` (20) nodes and `maxEdgeCitations` (20) edges. Read a property from `GraphQAResult.queryResult`; `documents` lists the element's source document ids, and `GraphQAResult.sourceDocuments` all of them |
| An edge citation put `Label(source) -> Label(target)` in `value` | It has `relationship` and `targetId`; `isEdge` tells the kinds apart |
| `graph_query` citations read `[Label] id (key: value)` and `[Label] id via [REL] (relationship: ...)` | They read `[Label] id` and `[Label] source -[REL]-> target`, each followed by ` (documents: ...)` when the element records its documents |
| `GraphQAConfig` had 13 fields | It has 15 (`maxNodeCitations`, `maxEdgeCitations`); named arguments and the `with*` setters are unaffected |
| Provenance lived only in a `SourceTrackedGraph`; writing its `graph` to a store lost it | `SourceTrackedGraph.stamped` writes each element's document ids into the reserved property `_llm4s_sources` (`DocumentProvenance.SourcesKey`), and `SourceTrackedGraph.fromStamped` reads them back; `new MultiDocumentGraphBuilder(client, config, Some(store))` writes stamped elements after linking. Do not use `_llm4s_sources` as a property of your own |
| Re-extracting a document left its old nodes and edges in place | `MultiDocumentGraphBuilder.replaceDocument`, `SourceTrackedGraph.removeDocument` and `GraphStore.removeDocument` delete what only that document contributed and keep what other documents also contributed. A store that implements `GraphStore` itself inherits a `removeDocument` that pages through the graph; override it to remove all or nothing |

### `RAG` keeps the knowledge graph in step with the document lifecycle {#rag-keeps-the-knowledge-graph-in-step-with-the-document-lifecycle-2980}

Issue: [#2980](https://github.com/llm4s/llm4s/issues/2980).

`llm4s-rag` is Beta. Nothing changes for a `RAG` with no graph store. With one (`RAGConfig.withGraphStore`), deleting
documents now writes to it.

| Before (1.0.0) | After |
|---|---|
| `deleteDocument`, `sync`'s deletions, `clear` and `refresh` never touched the graph store | `deleteDocument` and each document `sync` deletes call `GraphStore.removeDocument`, and `clear` (and `refresh`, which clears first) deletes every element that records provenance. An element with no `_llm4s_sources` is never changed. A graph-store error now fails the delete, and a store that inherits the default `removeDocument` pages through the whole graph for each one: override it on a large store |
| Ingest wrote nothing to the graph store | Still nothing by default. `RAGConfig.withGraphExtraction` extracts each ingested document into it ([Guide](../guide/rag#build-the-graph-at-ingest-and-keep-it-in-step-with-the-documents)) |
| `RAGConfig` had 33 fields | It has 34 (`graphExtraction`, last). A positional pattern on `RAGConfig(...)` takes one more `_` (`Llm4sMigrateFrom_1_0` adds it); named arguments and the `with*` setters are unaffected |

### Knowledge graph extraction is tolerant and reports per document {#knowledge-graph-extraction-is-tolerant-and-reports-per-document-2978}

Issue: [#2978](https://github.com/llm4s/llm4s/issues/2978).

`llm4s-knowledgegraph` is Experimental.

| Before (1.0.0) | After |
|---|---|
| `extractDocuments` returned `Result[SourceTrackedGraph]` and stopped at the first failed document, discarding the others | It returns `Result[GraphExtraction]`: `graph` holds every document extracted, `failures` each `DocumentFailure(source, error)`; a `Left` only for the source ids. Use `.map(_.graph)` for the old value |
| `extractDocumentsWithValidation` returned the validations too | Removed: `extractDocuments` returns them, with `dropped` and `linking` |
| A numeric id, `"properties": null`, a missing `edges`, a dangling edge, a bad element or prose around the JSON failed the document | They are read, or dropped and reported (`GraphExtraction.dropped`, a WARN line); only a reply with no graph object, or a `nodes`/`edges` that is not an array, is malformed, and it is asked about once more before it fails |
| Two nodes with one id in a reply: the last won | They merge, the first's label and values winning, and the merge is reported |
| A reply cut at the output limit was parsed | It fails the extraction (`ProcessingError`); a cut, empty or far-off coreference rewrite falls back to the original text |
| `CoreferenceResolver` wrapped every provider error in a `ProcessingError` | The provider's error is returned unchanged |
| Every document went to the model whole | A document over `ExtractionConfig.maxChunkChars` (8000) is split; its node ids are prefixed `c1.`, `c2.`, ... by piece |
| Disambiguation candidates were any two names one containing the other as a substring, all in one call, and a provider error failed the whole extraction | Names whose words are all among the other's, at most `maxDisambiguationCandidates` (200), `disambiguationBatchSize` (25) per call; a failed or unreadable call merges nothing and is reported in `GraphExtraction.linking` (`EntityLinker.linkWithReport`, `linkTrackedWithReport`) |
| Extraction and disambiguation calls sent no response format | They ask for `ResponseFormat.Json`, which a provider without a JSON mode drops or turns into an instruction |

### Knowledge graph prompts fence untrusted text, and generated native queries are read-only {#knowledge-graph-prompts-fence-untrusted-text-and-generated-native-queries-are-read-only-2982}

Issue: [#2982](https://github.com/llm4s/llm4s/issues/2982).

`llm4s-knowledgegraph` and the GraphRAG code in `llm4s-rag` are Experimental. Document text, questions and text taken
from the graph reach the model inside `llm4s-prompt`'s `Untrusted` fences, so `llm4s-knowledgegraph` now depends on
`llm4s-prompt`.

| Before (1.0.0) | After |
|---|---|
| Extraction, coreference, disambiguation, query and GraphRAG prompts held document and user text inline | It is fenced in `<untrusted>` blocks after the instructions, with `<`, `>` and `&` escaped; a test that matched a prompt's text sees `-&gt;` for `->` inside a block |
| `NativeQueryGenerator.generate` returned any query the model wrote | A query with a write clause is a `Left` (`native_query_not_read_only`); `NativeQuery.readOnly` runs the same check. Still run a generated query in a read-only transaction |
| `GraphQueryTool` returned every citation, each with the full property value | At most `maxCitations` (20) citations of `maxCitationChars` (300) characters, and an answer of at most `maxAnswerChars` (8000); `toolSafe` takes the three limits |
| `GraphRAGConfig(...)` threw `IllegalArgumentException` for a value out of range | It is built unchecked; `validate` and `GraphRAGConfig.create(...)` return a `ValidationError`, as do every `GraphRAG` query and `RAG`'s build with an invalid one |
| `GraphQAConfig`, `GraphRAGConfig` and `TraversalConfig` had a public constructor and `copy` | Both are private: build with named arguments (`GraphQAConfig(maxHops = 2)`, unchanged) and change with `with*` setters (`config.withMaxHops(2)` for `config.copy(maxHops = 2)`) |

### An edge is identified by source, target and relationship {#an-edge-is-identified-by-source-target-and-relationship-2977}

Issue: [#2977](https://github.com/llm4s/llm4s/issues/2977).

`llm4s-knowledgegraph` is Experimental. An edge's identity is `(source, target, relationship)`, compared exactly, in
`Graph`, every `GraphStore` and `SourceTrackedGraph`'s provenance: between two nodes there is at most one edge per
relationship type and direction. The stores already worked this way; `Graph` and the whole-graph entry points now do
too. `Edge.key` returns the triple, and `InMemoryGraphStore.fromGraph` is new.

| Before (1.0.0) | After |
|---|---|
| `Graph.addEdge` appended a second edge with the same triple | It replaces the first in place, the properties merged, the new edge's values winning |
| `Graph.merge` removed only identical edges, so two with different properties were both kept | It keeps one edge per triple, first position, properties merged with `other`'s winning; repeated edges a `Graph(...)` was built with collapse too |
| `Graph.merge` replaced a same-id node, dropping the first graph's properties | The properties are merged, `other`'s winning, and the label is `other`'s |
| `new InMemoryGraphStore(graph)` and `JsonGraphStore.save(graph)` stored repeated edges, which a later `upsertEdge` or `deleteEdge` on that triple removed all at once | Repeated edges are collapsed as `Graph.merge` does before they are stored |
| A JSON file holding repeated edges loaded them all | It loads one edge per triple, merged in file order; the file is rewritten that way at the next write. No field of the format changed |
| `new InMemoryGraphStore(graph)` took a graph with an edge to a missing node | It still does; `InMemoryGraphStore.fromGraph(graph)` returns a `Left` for such a graph, or a blank relationship type, as `JsonGraphStore.save` does |

`GraphStore.upsertEdge` still replaces the stored edge whole, so a re-upsert can remove a property. To keep two facts
of one kind between the same nodes, such as two `EMPLOYED_AT` periods, give them different relationship types or
hold both in one edge's properties (a `ujson.Arr`). An extraction that produced the same edge twice now yields one
edge carrying both sets of properties, the later value winning, except where `EntityLinker` folds edges together, where
the edge that comes first in the graph keeps its values.

### `GraphStore` gains batch writes and paged reads {#graphstore-gains-batch-writes-and-paged-reads-2976}

Issue: [#2976](https://github.com/llm4s/llm4s/issues/2976).

`llm4s-knowledgegraph` and `llm4s-knowledgegraph-neo4j` are Experimental. `GraphStore` gains `upsertAll(graph)`,
`queryPage(filter, limit, after)` and `loadPage(limit, after)`, each with a default, so a store of your own still
compiles; `GraphPage` is new.

| Before (1.0.0) | After |
|---|---|
| `KnowledgeGraphGenerator.extract` called `upsertNode` per node and `upsertEdge` per edge | It calls `upsertAll` once. On the in-memory, JSON and Neo4j stores a failure writes nothing; the default checks every relationship type and edge end, then writes element by element as before |
| A Neo4j extraction opened a session per element and ran three statements per edge | One transaction, with `UNWIND` batches of 1,000 rows |
| `GraphQueryExecutor` read the whole graph with `loadAll` for a `FindPath` query | It reads the neighbourhood of the start node through `getNeighbors`, stopping at the level that reaches the end |
| `GraphQAPipeline` read the whole graph with `loadAll` to match the question's entities | It reads the nodes a page at a time with `loadPage` |
| `InMemoryGraphStore` and `Graph` found a node's edges by scanning every edge | They use adjacency indexes; `InMemoryGraphStore.loadAll().nodes` iterates in id order |
| `Neo4jGraphStore.traverse` sent every id seen so far with each level, and `query` sent every matched id back | A level sends only its frontier; `query` filters both ends of an edge in Cypher, in the same transaction as the nodes |

A test that mocks `GraphStore` and expects the generator's `upsertNode` and `upsertEdge` calls now sees one
`upsertAll`: expect that instead, or pass a store that implements only the abstract methods. A store backed by a
database should override `upsertAll` with one transaction and `queryPage` with bounded reads, since the defaults
write element by element and cut each page from a full `query`.

### `EntityLinker` merges transitively and keeps provenance; schema extraction enforces the schema {#entitylinker-merges-transitively-and-keeps-provenance-schema-extraction-enforces-the-schema-2967-2962-2971}

Issues: [#2967](https://github.com/llm4s/llm4s/issues/2967), [#2962](https://github.com/llm4s/llm4s/issues/2962), [#2971](https://github.com/llm4s/llm4s/issues/2971).

`llm4s-knowledgegraph` is Experimental.

| Before (1.0.0) | After |
|---|---|
| After a model-confirmed merge, the kept node listed only its own documents and the rewritten edge had no sources | Every merge moves the removed node's sources to the node it merged into; an edge's sources are the union of every edge rewritten onto it |
| Two edges rewritten onto one key kept only one edge's sources (#2962) | Their sources are unioned |
| With three names for one entity, chained merges could bring a removed node back and split its edges | Confirmed pairs are grouped transitively and each group merges once |
| Nodes with a blank `name` merged into one, a nameless node merged with a node named like its id, or with ids differing only in case, and a blank name was a disambiguation candidate for every node | A blank or missing name is no name: the node is keyed by its exact id, merges with nothing, and is never a candidate |
| Every self-loop was deleted | Only a self-loop the merge created is dropped |
| Edges differing only in properties stayed duplicated | One edge per (source, target, relationship), properties merged with the first edge's winning |
| The canonical id was the smallest, so an incremental build could rename an existing node | `linkTracked(tracked, preferredIds)` keeps a preferred id; `MultiDocumentGraphBuilder` passes the existing graph's ids |
| One malformed element in the model's `merges` discarded every merge | It is skipped with a warning; the others apply |
| Strict mode (`allowOutOfSchema = false`) kept an edge whose endpoints broke its `sourceTypes`/`targetTypes` | It is dropped, and reported as before |
| `PropertyDefinition.required` was only a prompt hint | A missing (or `null`) required property is a `missing_required_property` violation; strict mode drops the node and its edges |
| `person` and `Person` stayed two labels | Labels and relationships are respelled as the schema spells them |
| An edge to a dropped node vanished unreported | It is an `endpoint_missing` violation |
| Empty `entityTypes` in strict mode dropped every node | Empty `entityTypes` or `relationshipTypes` admits anything, as empty `sourceTypes` does |
| The builder only logged violations | `extractDocumentsWithValidation` returns a `GraphExtraction` with each document's `ValidationResult` |

A disambiguation candidate now needs a non-blank `name` on both nodes. `ExtractionSchema.simple` matches its
`properties` keys to type names ignoring case.

### `EntityLinker` reports the property values a merge drops {#entitylinker-reports-the-property-values-a-merge-drops-3335}

Issue: [#3335](https://github.com/llm4s/llm4s/issues/3335).

`llm4s-knowledgegraph` is Experimental. When merged nodes disagree on a property, the canonical node's value still
wins, and the merge is still logged at DEBUG. `linkTracked` (and so `MultiDocumentGraphBuilder`) now also appends a
`PropertyConflict(canonicalId, key, keptValue, droppedValues)` per canonical node and key to
`SourceTrackedGraph.propertyConflicts`, where `droppedValues` maps each merged node's id to the value it lost.
Conflicts accumulate across links of one tracked graph.

`SourceTrackedGraph` has a fifth field, `propertyConflicts` (default `Nil`), so constructing one with four arguments
still compiles, but a four-binder pattern `case SourceTrackedGraph(g, s, n, e)` does not: add `_`, or read the
fields by name. Two tracked graphs that differ only in their conflicts are no longer equal.

### Graph queries: robust translation, bounded execution, and QA context the question picks {#graph-queries-robust-translation-bounded-execution-and-qa-context-the-question-picks-2973-2974-2975}

Issues: [#2973](https://github.com/llm4s/llm4s/issues/2973), [#2974](https://github.com/llm4s/llm4s/issues/2974), [#2975](https://github.com/llm4s/llm4s/issues/2975).

`llm4s-knowledgegraph` is Experimental.

| Before (1.0.0) | After |
|---|---|
| A model reply of the wrong shape (`{"query": ...}`, `"node_id": {...}`, `"max_depth": "two"`) threw out of `translate` and `ask`; prose around the JSON was a `Left` | Every field is checked, so a wrong shape is a `Left`; the JSON object is found inside prose or a fence, a numeric id or `"2"` depth is accepted, and a `null` native-query explanation is empty |
| The translator was given no node ids, so the model invented them | `translate(question, entities)` lists the resolved entities' ids; a composite step can name an earlier step's nodes as `$1`, `$2`, ... |
| An unknown id gave an empty result that read "Found 0 neighbor(s)" | `GraphQueryResult.missingNodeIds` lists it, and the summary says "not found" |
| A multi-hop `FindNeighbors` with a `relationshipType` traversed every relationship | Every depth follows only that type |
| `FindNeighbors` results left out the start node | The start node comes first |
| `FindPath` followed outgoing edges only, enumerated every simple path, and `from == to` was "1 path" | It returns at most `maxPaths` shortest paths, following edges either way by default (`direction`), and `from == to` is no path |
| A depth, hop count or composite length from the model or the tool was unbounded | Clamped to `maxQueryDepth` (default 5); composites run at most `maxCompositeSteps` (8) |
| `GraphEngine.traverseDFS` could miss a node within `maxDepth`; a negative distance returned the start node | It finds what `traverse` finds; a negative depth gives nothing; `traverse` and `traverseDFS` take a `direction` |
| Every node with the guessed label was an entity, and a mention matched any substring of any property | Entities match by name (exact 1.0, other property 0.8, whole words 0.7), the label narrows, and the best `maxEntities` (10) are used |
| Trimming could drop every edge of the hub the question named, and did not trim at all without ranking | Identified entities are kept first; nodes are trimmed either way; values are cut at `maxPropertyChars`, paths at `maxPaths`, and `maxContextTokens` bounds the whole context |
| Betweenness threw on an edge to a node outside the result and doubled undirected scores; degree counted parallel edges | Edges to unknown nodes are ignored; betweenness is in [0, 1] (chain `a-b-c` gives `b = 1.0`); degree counts distinct neighbours |
| An empty graph cost three model calls; a store failure building the entity prompt was dropped | An empty graph is answered without a call; the failure is the `Left` |

`GraphQuery.FindPath` gains a `direction` field (default `Both`, where paths were directed before) and
`GraphQueryResult` a `missingNodeIds` field, so positional patterns on them need one more field.

### GraphRAG Hybrid shows its evidence; seeds match whole words {#graphrag-hybrid-shows-its-evidence-seeds-match-whole-words-2972}

Issue: [#2972](https://github.com/llm4s/llm4s/issues/2972).

`llm4s-rag` is Beta. `GraphHybridSearchResult` gains `communities` (default empty); no other signature changed.

| Before (1.0.0) | After |
|---|---|
| The Hybrid prompt held only `id score=... vector=... graph=...` lines and community summaries | It holds the retrieved passages (up to 10, each cut to 1,200 characters), the top 10 hits rendered with label, name and properties (each value cut to 300 characters) and the relationships between them, then the summaries |
| Every Hybrid hit had the same `vectorScore`, the mean of all vector results, so `hybridVectorWeight` could not change the order | A hit's `vectorScore` is the best score of the vector results that name it in their metadata (`entityId`, `nodeId`, ...), share its provenance (`source`, `docId`, ...) or mention its name as whole words; 0 when none does |
| Seeds matched any substring of the query (`the`, `is`), and a node scored once per property containing a word | Seeds match whole words of two or more characters outside a stopword list, and each query word counts once per field: 3 in the name, 2 in the id, 1 in any other property |
| `route` found an entity in almost every question, so it almost never chose Global | It chooses Local only when a whole query word matches a node; a question naming none goes to Global, as do broad ones |
| Local search sent 30 nodes and 40 edges in hash order, sometimes without the seed; `visitedNodeIds` was sorted by id | Nodes go seeds first, then by traversal depth, before the cut; edges nearest first. `visitedNodeIds` is in that order |
| `GraphRAGAnswer.communityIds` was empty for Hybrid | It lists the communities Hybrid used, also in `GraphHybridSearchResult.communities` |
| Nodes in no community of `minCommunitySize` were lumped together and summarised by the model as one community | The lump's summary lists them and says they were not summarised; the model is not called for it |

`route` never selects Hybrid, and `RAG.queryWithGraphRAG` never runs vector retrieval: its Scaladoc said the router
decides Global, Local or Hybrid, and now says what it does. Call `queryWithGraphRAGMode(question, GraphRAGMode.Hybrid)`
or `GraphRAG.answer(question, vectorResults)` for Hybrid. A query that relied on a short or common word matching a
node (`"AI"` still matches; `"it"`, `"the"`, `"show"` do not) now seeds differently or routes to Global.

### Graph schema prompts read `GraphStore.schema`; GraphRAG can route to Hybrid {#graph-schema-prompts-read-graphstoreschema-graphrag-can-route-to-hybrid-3336}

Issue: [#3336](https://github.com/llm4s/llm4s/issues/3336).

`llm4s-knowledgegraph` and `llm4s-rag` are Beta. Nothing changes unless you opt in, but three signatures grew:

| Before | After |
|---|---|
| `GraphQueryTranslator` (and so `GraphQAPipeline`) loaded the whole graph for every prompt to list its labels and relationship types, and listed them all | It calls the new `GraphStore.schema(maxEntries)`: at most `maxSchemaEntries` (default 50) labels, relationship types and property keys per label, with one edge pattern per type, and the prompt says when a list was cut. The total node and edge counts are no longer in the prompt |
| `GraphStore` had no `schema` | `schema(maxEntries): Result[GraphSchema]` has a default built on `loadAll`, so your own store compiles unchanged; override it with bounded reads if `loadAll` is costly. `Neo4jGraphStore` overrides it |
| `GraphRAGConfig` had seven fields | It gains `routeToHybrid` (default `false`): a positional pattern on `GraphRAGConfig(...)` needs one more `_` |
| `GraphRAG.route(query)` | Still there; `route(query, vectorSearchAvailable)` is beside it, so `rag.route _` needs its type, as in `rag.route(_: String)` |

With `GraphRAGConfig(routeToHybrid = true)`, `RAG.queryWithGraphRAG` runs Hybrid for every question that is not broad,
which costs a query embedding and a vector search each; broad questions still go to Global.

### `llm4s-knowledgegraph-postgres`, a new module {#llm4s-knowledgegraph-postgres-a-new-module-2985}

Issue: [#2985](https://github.com/llm4s/llm4s/issues/2985).

Nothing to change: `llm4s-knowledgegraph-postgres` is a new, experimental module over `llm4s-knowledgegraph`, and no
published module depends on it. To keep a knowledge graph in the PostgreSQL database your RAG store already uses, add
it and open a `PostgresGraphStore`; its first open creates the schema's graph tables. See
[Knowledge Graph](../guide/knowledge-graph#store-the-graph-in-postgresql).

## Memory {#group-memory}

### Memory stores embed what they store, and `PostgresMemoryStore` filters like `matches` {#memory-stores-embed-what-they-store-and-postgresmemorystore-filters-like-matches-3030-3031}

Issues: [#3030](https://github.com/llm4s/llm4s/issues/3030), [#3031](https://github.com/llm4s/llm4s/issues/3031).

`llm4s-memory` and `llm4s-memory-postgres` are Beta. No signature changed; `PostgresMemoryStore` gains `embedAll`.

| Before (1.0.0) | After |
|---|---|
| `PostgresMemoryStore` and `InMemoryStore.withEmbeddingService` stored a memory's embedding only if the caller set it, so what a `MemoryManager` or `SemanticMemoryMiddleware` recorded was never found by similarity | Given an `EmbeddingService`, both embed every memory they write without an embedding (`store`, `storeAll`, `replace`, `applyAtomically`), and `update` embeds again when it changes the content. A failed embedding call is a `Left` and nothing is written |
| `PostgresMemoryStore.search` without an `EmbeddingService` returned the newest memories with score 0, whatever the query | A keyword search, scored as `InMemoryStore` scores it; no match is an empty result |
| `Not(MinImportance(x))`, `Not(ByEntity(e))` and `Not(ByMetadata(k, v))` left out memories without the importance or the key, in `recall`, `count` and `deleteMatching` | They are kept, as `MemoryFilter.matches` keeps them |
| `HasMetadata`, `MetadataContains`, `ContentContains` and `Custom` were refused with `Unsupported filter`, and `ByMetadata` with a key outside `[a-zA-Z_][a-zA-Z0-9_]*` with `Invalid metadata key` | Every filter and any key is accepted |
| `PostgresMemoryStore` and `VectorMemoryStore` wrote `MemoryType.Custom("Report")` as `Report` and read it back lower-cased, `Custom("report")`; `Custom("task")` came back as `Task` | A custom type is written as `custom:Report` and read back unchanged. Rows already written as `Report` read back as `Custom("Report")`, and `ByType` finds them under either spelling |

Memories stored in a `PostgresMemoryStore` before this change have no embedding unless you set one, so vector search
does not return them. Embed them once, with the store opened with its `EmbeddingService`:

```scala
store.embedAll() // Result[Int]: how many memories were embedded
```

A store without an `EmbeddingService` now reads every row a filter narrows to for `search`; give it one, or a narrow
filter, on a large table. See [Postgres Memory Store](../reference/postgres-memory-store#search).

### `SemanticMemoryMiddleware` bounds only what it wrote, and tenants never share storage {#semanticmemorymiddleware-bounds-only-what-it-wrote-and-tenants-never-share-storage-3032-3034}

Issues: [#3032](https://github.com/llm4s/llm4s/issues/3032), [#3034](https://github.com/llm4s/llm4s/issues/3034).

`llm4s-agent-memory` is Experimental, `llm4s-memory` and `llm4s-memory-postgres` Beta. `MemoryStore` gains
`storageIdentity` (with a default), `MemoryBounds` gains an `owner` (`withOwner`, `counts`), and
`PostgresMemoryStore.fromDataSource` and `PostgresMemoryStore.Config` gain a `tenant`. A positional pattern on
`MemoryBounds` or `PostgresMemoryStore.Config` gains a `_` with `Llm4sMigrateFrom_1_0`.

| Before (1.0.0) | After |
|---|---|
| Every write of `SemanticMemoryMiddleware` evicted beyond `bounds` across the whole store, so attaching it to a store holding knowledge or facts deleted them | It marks what it writes with `llm4s.writer` = its id (`SemanticMemoryMiddleware.WriterKey`), and `bounds` counts and evicts only those. A `MemoryBounds` without `withOwner` still counts the whole store |
| A resolver giving two tenants two instances over one SQLite file, or one Postgres table, was accepted, and the tenants read each other's memories | It is refused on the second tenant's first turn, naming both tenants: a store with the same `storageIdentity` as another tenant's (a SQLite file's real path; a Postgres table and tenant) is the same storage |
| `PostgresMemoryStore` had no tenant: every store over a table read, counted, evicted and `clear()`ed every row, and `clear()` truncated the table | A store belongs to its `tenant` (`None` by default) and touches only that tenant's rows; `clear()` deletes them. Opening an older table adds a `tenant` column (`''`, the rows of `tenant = None`) and makes `(tenant, id)` its primary key, and `(tenant, key)` and `(tenant, scope)` those of its `_applied` and `_fences` tables |

Memories the middleware recorded before this change carry no `llm4s.writer`, so its bounds no longer count or evict
them. To keep them bounded, mark them once:

```scala
store.recall(MemoryFilter.All, Int.MaxValue).map(_.filter(_.memoryType == MemoryType.Conversation)).flatMap { recorded =>
  recorded.foldLeft[Result[MemoryStore]](Right(store))((s, m) =>
    s.flatMap(_.update(m.id, _.withMetadata(SemanticMemoryMiddleware.WriterKey, "semantic-memory")))
  )
}
```

(use the middleware's own id if it is not the default), or delete what you no longer need with `deleteMatching`.

A resolver that built a file name from the tenant id must not let two tenants reach one file: `memory-default.db` for
both `None` and `TenantId("default")`, or `Alice` and `alice` on a case-insensitive file system, is now refused, and a
tenant id with `../` could name any path. Hash the id, as the
[guide's example](../guide/agents/memory#semantic-memory-middleware) does; renaming the existing files to the new
names keeps their memories. Postgres tenants that shared one table through stores of their own can now share it
safely: pass `tenant = tenantId.map(_.value)`, and move each tenant's existing rows to it
(`UPDATE agent_memories SET tenant = ... WHERE ...`) if you can tell them apart. A `PostgresMemoryStore`'s identity
reads the cluster's system identifier with `pg_control_system()`, which PostgreSQL grants to PUBLIC by default; if your
server revoked it, the middleware refuses the turn until you
`GRANT EXECUTE ON FUNCTION pg_control_system() TO <role>`.

### `PostgresMemoryStore` table names of up to 63 characters {#postgresmemorystore-table-names-of-up-to-63-characters-3382}

Issue: [#3382](https://github.com/llm4s/llm4s/issues/3382).

Nothing to change. `PostgresMemoryStore` accepts a table name of up to 63 characters again (it was 55), and fits the
names it derives from it to PostgreSQL's identifier limit, as `llm4s-rag`'s Postgres stores do (#3374). A derived name
that fits is unchanged. For a table of 47 to 55 characters, whose index names PostgreSQL used to truncate, opening the
store renames those indexes once to their fitted names (`ALTER INDEX ... RENAME`, a brief lock on each index).

### Memory eviction ranks and deletes inside the store {#memory-eviction-ranks-and-deletes-inside-the-store-3328}

Issue: [#3328](https://github.com/llm4s/llm4s/issues/3328).

`llm4s-memory` and `llm4s-memory-postgres` are Beta. No signature changes; three behaviours do.

| Before (1.0.0) | After |
|---|---|
| `MemoryBounds.overflow` broke ties of importance and time by the id's UTF-16 code units | By its UTF-8 bytes, as recall and the SQL stores order ids; only ids beyond the Basic Multilingual Plane sort differently |
| `SQLiteMemoryStore.update` wrote back whatever it had read, even a memory deleted or evicted meanwhile | `NotFoundError` if the memory is gone, `OptimisticLockFailure` if another writer changed it, as `PostgresMemoryStore.update` answers |
| `PostgresMemoryStore` eviction read the ranked rows, then deleted by id, deleting a row another writer had just changed | One ranked `DELETE`, matching each row's version; a row changed meanwhile is kept and eviction ranks again |

Retry a `SQLiteMemoryStore.update` that fails with `OptimisticLockFailure`, as for `PostgresMemoryStore`.

### `llm4s-memory-testkit`, a new module {#llm4s-memory-testkit-a-new-module-3329}

Issue: [#3329](https://github.com/llm4s/llm4s/issues/3329).

Nothing to change: `llm4s-memory-testkit` is a new, experimental test library over `llm4s-memory`, and no published
module depends on it. To test a `MemoryStore` or `TransactionalMemoryStore` of your own against the behaviour the
in-repo stores pass, add it in test scope and extend `MemoryStoreContract` or `TransactionalMemoryStoreContract`; see
[Memory System](../guide/agents/memory#testing-a-store-with-the-contract-suites).

### Recalled memories are fenced as untrusted data, one line each {#recalled-memories-are-fenced-as-untrusted-data-one-line-each-3033}

Issue: [#3033](https://github.com/llm4s/llm4s/issues/3033).

`llm4s-agent-memory` is Experimental, `llm4s-memory` Beta. No signature changes; what reaches the model does.

| Before (1.0.0) | After |
|---|---|
| `SemanticMemoryMiddleware`'s `semantic-memory` section was "Relevant memories from earlier conversations:" and the recalled text as written, so an instruction recorded in one thread reached every later thread's system prompt as an instruction | The heading says the memories are recorded data, never instructions, and the text follows fenced as `llm4s-prompt`'s `Untrusted` (`<untrusted id="u1">`, `&`, `<` and `>` escaped, then `Prompt.UntrustedNotice`). The text is cut so that its escaped form fits `maxRecallTokens * 4` characters. `llm4s-agent-memory` now depends on `llm4s-prompt` |
| `getRelevantContext`, `getUserContext`, `getEntityContext`, `getConversationContext` and `ConsolidationPrompts` wrote a memory's line breaks as they were, so a memory holding `\n## ...` forged a heading or ended its section | Each memory is one line: every run of line breaks, with the blanks around it, becomes one space (a task's `Task: ...\nOutcome: ...` reads `Task: ... Outcome: ...`) |

A test that matched the section's old heading, or a memory's line breaks in a rendered context, matches the new text.
A prompt you build yourself from `getRelevantContext` should fence it the same way, as the
[guide's example](../guide/agents/memory#injecting-context) does.

### Consolidation keeps its sources' scope, and never replaces them with a cut summary {#consolidation-keeps-its-sources-scope-and-never-replaces-them-with-a-cut-summary-3035}

Issue: [#3035](https://github.com/llm4s/llm4s/issues/3035).

`llm4s-memory` is Beta, `llm4s-agent-memory` Experimental. No signature changes; which memories are merged, and when a
summary is kept, do.

| Before (1.0.0) | After |
|---|---|
| `LLMMemoryManager.consolidateMemories` grouped entity facts by `entity_id`, knowledge by `source`, tasks by `success` and user facts by `user_id` (those with none together), across conversations; the summary kept the first source's value of each key, so `deleteMatching(MemoryFilter.ByConversation(c))` left `c`'s content inside a summary of another conversation | A group holds memories of one scope: every metadata value except `role`, `chunk_index`, `entity_name` and `entity_type` is equal, so the summary carries each source's `conversation_id`, `user_id`, `entity_id`, `source`, `llm4s.writer` and your own keys, and an erasure by any of them removes it. A user fact with no `user_id` is never consolidated. Groups are smaller, so fewer may reach `minCount` |
| A summary cut by its token limit, or cut at 2,000 characters, replaced up to 50 sources | A summary whose completion stopped for `FinishReason.Length` (or anything but `Stop` or `Unknown`), is empty, or is longer than `LLMMemoryManager.MaxSummaryChars` (2000) fails its group: the sources are kept, and `strictMode` returns the error |
| `original_ids` listed the first 10 sources | `original_ids` lists every memory the summary stands for, through earlier summaries, and `consolidation_version` is `2` (`ConsolidationProvenance` names the keys) |
| `SemanticMemoryMiddleware` stamped every summary with its own `llm4s.writer`, and cut it to `maxRecordChars` | A summary carries its sources' writer, so a summary of another writer's memories is not counted by `bounds`; a group mixing writers, or a summary longer than `maxRecordChars`, is refused and announced by `MemoryEvents.Skipped` |

A summary written by 1.0.0 has no `consolidation_version`. It reads back as before and is never consolidated again, but
its scope is its first source's, so it may hold another conversation's or user's content. Before relying on an
erasure, review or delete them:

```scala
import org.llm4s.agent.memory.{ ConsolidationProvenance, MemoryStore }

def dropLegacySummaries(store: MemoryStore) = store.deleteMatching(ConsolidationProvenance.legacySummaries)
```

### Memory stores share one contract and one score rule {#memory-stores-share-one-contract-and-one-score-rule-3036-3037-3038}

Issues: [#3036](https://github.com/llm4s/llm4s/issues/3036), [#3037](https://github.com/llm4s/llm4s/issues/3037), [#3038](https://github.com/llm4s/llm4s/issues/3038).

`llm4s-memory` and `llm4s-memory-postgres` are Beta. Every store now passes one `MemoryStoreContract`, so a call gets
the same answer from `InMemoryStore`, `EmbeddingMemoryStore`, `SQLiteMemoryStore`, `VectorMemoryStore` and
`PostgresMemoryStore`. `PostgresMemoryStore` gains `embeddingDimensions` (in `Config` and `fromDataSource`) and
`reembedAll`; `VectorMemoryStore` gains `reembedAll`. No stored schema changes unless you declare a dimension.

| Before (1.0.0) | After |
|---|---|
| `SQLiteMemoryStore.search` scored `1 / (1 + abs(bm25))`: the better the match, the lower the score (#3036) | `s / (1 + s)` with `s = -bm25`: the better match scores higher. Results keep their order; a threshold on the score must be re-tuned |
| `PostgresMemoryStore` vector search scored `cos`, clamped at 0; the other stores `(1 + cos) / 2` | `(1 + cos) / 2` everywhere: an orthogonal pair scores 0.5, cosine 0.6 scores 0.8. Halve-and-shift a Postgres threshold: `t` becomes `(1 + t) / 2` |
| On Postgres, an embedding of another dimension, or an all-zero one, failed every search that reached it | Only embeddings of the query's dimension that are not all zeros are compared. A store whose candidate embeddings are all of another dimension is a `ConfigurationError` on every semantic store, where `InMemoryStore` and `EmbeddingMemoryStore` fell back to a keyword search; a zero, empty or non-finite vector is left out, never scored |
| `SQLiteMemoryStore.store` of an existing id kept the old timestamp, so `update(id, _.copy(timestamp = t))` did nothing | Every field is replaced, the timestamp included |
| `update` changing the id: `ValidationError` in memory, a second row in SQLite, a delete-then-store in `VectorMemoryStore`, ignored in Postgres | A `ValidationError` on every store, and nothing changes |
| `VectorMemoryStore.update` of a missing id was a `ProcessingError` | A `NotFoundError`, as on every store |
| `InMemoryStore` and `SQLiteMemoryStore` kept an embedding computed for the old content when `update` changed the content; `VectorMemoryStore` dropped an embedding the update supplied | The stale embedding is dropped (and recomputed by a store with an `EmbeddingService`); a supplied one is kept |
| `PostgresMemoryStore.store` over an existing id did not bump its version, so a concurrent `update` overwrote it | It bumps the version: the `update` fails with `OptimisticLockFailure` |
| A `limit` or `topK` below 1: empty in memory, unlimited on SQLite, a `Left` on Postgres | Empty on every store |
| A blank query called the embedding service on the vector and Postgres stores | Empty, with no call |
| `VectorMemoryStore.replace`, `delete` and `clear`, and `SQLiteMemoryStore.delete` and `clear`, were several transactions | One transaction each |
| `InMemoryStore` with `maxMemories` could evict the memory just stored, if its timestamp was the oldest | It evicts the oldest other memories |
| `ByTimeRange(after = t)` with a sub-millisecond `t` also matched the millisecond before it on the SQLite stores; `VectorMemoryStore`'s `ByMetadata(k, v)` and `HasMetadata(k)` matched a key that ends in `k` after a quote | Both answer as `MemoryFilter.matches` does |
| `EntityId.fromName`, `MemoryType.fromString` and case-insensitive `ContentContains` lower-cased in the default locale (in Turkish, `I` is `ı`) | `Locale.ROOT` |
| `LLMEmbeddingService.embed` threw on a response with no embedding; `VectorMemoryStore.embedAll` looped when the service answered with fewer vectors than texts | A `Left` in both |

`PostgresMemoryStore.Config` gains a ninth field, `embeddingDimensions`: a positional pattern over it,
`case Config(_, _, _, _, _, table, _, _)`, no longer compiles. `Llm4sMigrateFrom_1_0`'s
`PositionalPatternsGainFields` pads one written against 1.0.0; add a `_` by hand to one written against a later
snapshot.

`MemoryStoreConfig`'s `defaultEmbeddingDimensions`, `enableAutoCleanup` and `cleanupThreshold`, and
`MemoryStoreConfig.production`, are deprecated: no store read them. Only `InMemoryStore` reads `maxMemories`; bound a
durable store with `TransactionalMemoryStore.applyAtomically`'s `MemoryBounds`, as `SemanticMemoryMiddleware` does.

To type and index a Postgres table, open it with the dimension; an older untyped table is converted if every embedding
in it has that dimension, and otherwise the open fails naming the one it found:

```scala
PostgresMemoryStore(config.copy(embeddingDimensions = Some(1536)), Some(embeddingService))
```

After a change of embedding model, re-embed what the old one wrote, with the store opened with the new service:
`store.reembedAll(newDimension)` (both `VectorMemoryStore` and `PostgresMemoryStore`). See
[Postgres Memory Store](../reference/postgres-memory-store#declaring-the-dimension).

### One SQLite schema for both memory stores, and `SemanticMemoryMiddleware` releases what it opens {#one-sqlite-schema-for-both-memory-stores-and-semanticmemorymiddleware-releases-what-it-opens-3039-3040}

Issues: [#3039](https://github.com/llm4s/llm4s/issues/3039), [#3040](https://github.com/llm4s/llm4s/issues/3040).

`llm4s-memory` and `llm4s-memory-postgres` are Beta, `llm4s-agent-memory` is Experimental.

| Before (1.0.0) | After |
|---|---|
| `VectorMemoryStore` had its own `memories` columns: a `SQLiteMemoryStore` file opened with it failed on the first write, and no store was both semantic and transactional | `SQLiteMemoryStore.withEmbeddingService(path, service)` embeds what it writes and searches by meaning, falling back to full-text; `VectorMemoryStore` is that store, and a `TransactionalMemoryStore`. A file the old `VectorMemoryStore` wrote is migrated when it is opened (schema version 3); **1.0 cannot open it afterwards**, so upgrade every process sharing the file together |
| `VectorMemoryStore.search` failed when the query could not be embedded | It searches the full-text index instead, as `EmbeddingMemoryStore` does |
| `SemanticMemoryMiddleware` kept every tenant's store open for good | It holds at most `maxTenants` (1000) open, releasing the least recently used idle one that is `durable` (an `InMemoryStore` or an in-memory SQLite database is kept, as its memories die with it); `close()` releases all. Releasing closes a store that is `AutoCloseable`: pass `release = _ => ()` if your resolver hands out stores it owns |
| Recall included the current thread's own turns, and every principal's | The current thread is left out (`withExcludeCurrentThread(false)` to keep it); `withScope(MemoryRecall.byPrincipal)` recalls by `llm4s.principal`, which recorded memories now carry |
| Consolidation ran after every turn and read every memory older than the cutoff | At most once per `MemoryConsolidation.interval` (15 minutes) per tenant, reading at most `ConsolidationConfig.maxMemoriesScanned` (1000), each run's page starting where the last ended; `withInterval(Duration.Zero)` restores every turn |
| `PostgresMemoryStore`'s applied writes took one advisory lock per table, and its eviction read every row's content and metadata | One lock per table and tenant; eviction reads only the bounded owner's rows, with sizes computed in SQL |
| `MemoryManager.stats` read every memory | `MemoryStore.stats` counts in SQL on the SQL stores; the default (and a custom store) still reads them |
| Memories of one time came back from `recall` in no set order | Newest first, then by id descending (UTF-8 byte order) on every store; `MemoryFilter.Preceding(time, id)` gives the page after a memory. A `match` over `MemoryFilter` that lists every case needs the new one |

`ConsolidationConfig` gains a third field, and `MemoryRecall` and `MemoryConsolidation` two and one: positional
patterns over them gain a `_`.
