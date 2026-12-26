---
layout: page
title: Permission-Based RAG
description: "Add access control to RAG in LLM4S: organise documents in collections, grant principals access, and retrieve only what a user may read."
search_title: "Permission-based RAG with access control in Scala"
parent: RAG and Data
nav_order: 305
grand_parent: User Guide
type: guide
module: llm4s-rag
---

# Permission-Based RAG
{: .no_toc }

Enterprise-grade access control for RAG applications.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

## Overview

Permission-based RAG extends LLM4S with enterprise-grade access control for document retrieval. It is part of
`llm4s-rag`, with the PostgreSQL `SearchIndex` in `org.llm4s.rag.permissions.pg`:

```sbt
libraryDependencies += "org.llm4s" %% "llm4s-rag" % "{{ site.data.project.latest_release }}"
```

It enables you to:

- **Organize documents in collections** with hierarchical structure (e.g., `confluence/EN/archive`)
- **Control who can search** with collection-level `queryableBy` permissions
- **Fine-grained document access** with document-level `readableBy` permissions
- **Map users and groups** to efficient integer IDs for fast database queries
- **Query with patterns** like `*` (all), `confluence/*` (immediate children), `confluence/**` (all descendants)

**Key Features:**
- Two-level permission model (collection + document)
- Permission inheritance (a child adds restrictions to its parent's, never removes them)
- Pattern-based collection queries
- PostgreSQL backend with pgvector for efficient vector search
- Seamless integration with the existing RAG API

---

## Quick Start

### Prerequisites

You need PostgreSQL with pgvector extension:

```bash
# Using Docker
docker run -d --name pgvector -p 5432:5432 \
  -e POSTGRES_PASSWORD=postgres \
  pgvector/pgvector:pg16

# Or enable on existing PostgreSQL
psql -c "CREATE EXTENSION IF NOT EXISTS vector;"
```

### Minimal Example

```scala
import org.llm4s.config.Llm4sConfig
import org.llm4s.model.ModelRegistryService
import org.llm4s.rag.RAG
import org.llm4s.rag.RAG.RAGConfigOps
import org.llm4s.rag.permissions._
import org.llm4s.rag.permissions.pg.PgSearchIndex
import org.llm4s.security.Secret

// build needs the extension import above and a model registry; ProviderRegistry.default is a given.
given ModelRegistryService = Llm4sConfig.modelRegistryService().toOption.get

// 1. Create and initialize the SearchIndex
val searchIndex = PgSearchIndex.fromJdbcUrl(
  jdbcUrl = "jdbc:postgresql://localhost:5432/postgres",
  user = "postgres",
  password = Secret("postgres"),
  vectorTableName = "rag_vectors"
).getOrElse(throw new RuntimeException("Failed to create SearchIndex"))

searchIndex.initializeSchema().getOrElse(throw new RuntimeException("Failed to init schema"))

// 2. Create a collection
val collectionPath = CollectionPath.unsafe("my-docs")
searchIndex.collections.create(CollectionConfig.publicLeaf(collectionPath))

// 3. Build RAG with permission support
val rag = RAG.builder()
  .withEmbeddings("openai")
  .withSearchIndex(searchIndex)
  .build
  .getOrElse(throw new RuntimeException("Failed to build RAG"))

// 4. Ingest a document
rag.ingestWithPermissions(
  collectionPath = collectionPath,
  documentId = "doc-1",
  content = "LLM4S is a framework for building LLM-powered applications in Scala.",
  metadata = Map("source" -> "readme")
)

// 5. Query with permissions
val results = rag.queryWithPermissions(
  auth = UserAuthorization.Admin,  // Admin bypasses all checks
  collectionPattern = CollectionPattern.All,
  queryText = "What is LLM4S?"
)

results.foreach { r =>
  r.foreach(result => println(s"${result.id}: ${result.content.take(50)}..."))
}

// 6. Cleanup
rag.close()
searchIndex.close()
```

---

## Core Concepts

### Principal IDs

Principals represent users and groups. They're mapped to integers for efficient database queries:

```scala
import org.llm4s.rag.permissions._

// Users have positive IDs
val userId = PrincipalId.user(42)     // Creates PrincipalId(42)
userId.isUser   // true
userId.isGroup  // false

// Groups have negative IDs
val groupId = PrincipalId.group(5)    // Creates PrincipalId(-5)
groupId.isUser   // false
groupId.isGroup  // true

// Create from raw value
PrincipalId.fromRaw(42)   // Right(PrincipalId(42))
PrincipalId.fromRaw(-5)   // Right(PrincipalId(-5))
PrincipalId.fromRaw(0)    // Left(error) - zero not allowed
```

### External Principals

External principals are human-readable identifiers that get mapped to integer IDs:

```scala
import org.llm4s.rag.permissions._

// User by email
val user = ExternalPrincipal.User("john@example.com")
user.externalId  // "user:john@example.com"

// Group by name
val group = ExternalPrincipal.Group("engineering")
group.externalId  // "group:engineering"

// Parse from string
ExternalPrincipal.parse("user:john@example.com")  // Right(User("john@example.com"))
ExternalPrincipal.parse("group:admins")           // Right(Group("admins"))
ExternalPrincipal.parse("invalid")                // Left(error)
```

### Collection Paths

Collections use hierarchical paths with forward-slash separators:

```scala
import org.llm4s.rag.permissions._

// Create with validation
val path = CollectionPath.create("confluence/EN/archive")
// Right(CollectionPath(Seq("confluence", "EN", "archive")))

// Path properties
path.foreach { p =>
  p.value      // "confluence/EN/archive"
  p.depth      // 3
  p.name       // "archive" (final segment)
  p.isRoot     // false
  p.parent     // Some(CollectionPath("confluence/EN"))
}

// Hierarchy relationships
val parent = CollectionPath.unsafe("confluence")
val child = CollectionPath.unsafe("confluence/EN")
val grandchild = CollectionPath.unsafe("confluence/EN/archive")

child.isChildOf(parent)           // true
grandchild.isChildOf(parent)      // false (not direct child)
grandchild.isDescendantOf(parent) // true

// Invalid paths are rejected
CollectionPath.create("path with spaces")  // Left(error)
CollectionPath.create("")                  // Left(error)
```

### Collection Patterns

Patterns filter which collections to search:

```scala
import org.llm4s.rag.permissions._

// Match all collections
CollectionPattern.All

// Match exact path
CollectionPattern.Exact(CollectionPath.unsafe("confluence/EN"))

// Match immediate children only
CollectionPattern.ImmediateChildren(CollectionPath.unsafe("confluence"))
// Matches: confluence/EN, confluence/DE
// Does NOT match: confluence/EN/archive

// Match all descendants
CollectionPattern.AllDescendants(CollectionPath.unsafe("confluence"))
// Matches: confluence, confluence/EN, confluence/EN/archive, confluence/DE

// Parse from string
CollectionPattern.parse("*")              // All
CollectionPattern.parse("confluence")     // Exact
CollectionPattern.parse("confluence/*")   // ImmediateChildren
CollectionPattern.parse("confluence/**")  // AllDescendants
```

### User Authorization

Authorization context contains the user's principal IDs:

```scala
import org.llm4s.rag.permissions._

// Create for a user with group memberships
val auth = UserAuthorization.forUser(
  userId = PrincipalId.user(42),
  groups = Set(PrincipalId.group(1), PrincipalId.group(2))
)
auth.principalIds  // Set(PrincipalId(42), PrincipalId(-1), PrincipalId(-2))
auth.isAdmin       // false

// Admin bypasses all permission checks
val adminAuth = UserAuthorization.Admin
adminAuth.isAdmin  // true

// Anonymous user (no permissions)
val anonAuth = UserAuthorization.Anonymous
anonAuth.principalIds.isEmpty  // true

// Check if user includes a specific principal
auth.includes(PrincipalId.user(42))  // true
auth.includes(PrincipalId.group(1))  // true
auth.includes(PrincipalId.user(99))  // false
```

---

## Collections

### Creating Collections

Collections are created through the `CollectionStore`:

```scala
import org.llm4s.rag.permissions._

val collections = searchIndex.collections

// Public leaf collection (anyone can query, can contain documents)
val publicConfig = CollectionConfig.publicLeaf(
  CollectionPath.unsafe("public-docs")
)
collections.create(publicConfig)

// Restricted collection (only specific groups can query)
val restrictedConfig = CollectionConfig.restrictedLeaf(
  path = CollectionPath.unsafe("internal"),
  queryableBy = Set(PrincipalId.group(1))  // Only engineering group
)
collections.create(restrictedConfig)

// Parent collection (can have sub-collections, not documents)
val parentConfig = CollectionConfig.publicParent(
  CollectionPath.unsafe("confluence")
)
collections.create(parentConfig)

// Fluent configuration
val config = CollectionConfig(CollectionPath.unsafe("my-collection"))
  .withQueryableBy(PrincipalId.group(5))
  .withQueryableBy(Set(PrincipalId.user(1), PrincipalId.user(2)))
  .withMetadata("description", "My documents")
  .asLeaf
```

### Hierarchical Structure

Collections form a tree structure:

```
SearchIndex
├── confluence (parent, queryableBy: [employees])
│   ├── confluence/EN (leaf, inherits + can restrict)
│   ├── confluence/DE (leaf, inherits)
│   └── confluence/archive (leaf, inherits)
├── internal (parent, queryableBy: [admins])
│   └── internal/hr (leaf, queryableBy: [hr-team])
└── public (leaf, queryableBy: [])  ← empty = public
```

**Rules:**
- Parent collections cannot contain documents (only sub-collections)
- Leaf collections can contain documents
- When you create a child of an empty leaf, the leaf becomes a parent. A leaf that holds documents cannot be given
  children: `create` and `ensureExists` return a `ValidationError`, and the leaf and its documents are unchanged
- Permissions are inherited: a user must pass every restricted collection on the path, so a child can only narrow who
  reaches it

```scala
// Create parent first
collections.create(CollectionConfig.publicParent(CollectionPath.unsafe("confluence")))

// Create child - parent automatically becomes non-leaf
collections.create(CollectionConfig.publicLeaf(CollectionPath.unsafe("confluence/EN")))

// Or use ensureExists to create parent hierarchy automatically
collections.ensureExists(CollectionConfig.publicLeaf(
  CollectionPath.unsafe("deep/nested/collection")
))
// Creates: deep (parent), deep/nested (parent), deep/nested/collection (leaf)
```

`ensureExists` returns an existing collection only when its `queryableBy` and leaf flag are the ones asked for; one
that differs is a `ValidationError`, so ensuring a restricted collection never hands back a public one of the same
path. Missing parents are created public. `restrictedLeaf` and `restrictedParent` refuse an empty principal set
(`IllegalArgumentException`): an empty set means public, and a set built from a lookup that found nobody would
otherwise make the collection public. Use `publicLeaf` or `publicParent` for a public collection.

### Visibility

A `Visibility` says who may read a collection or a document at its own level without an empty set: `Public` (no
restriction at this level), `Restricted` (any one of a non-empty set of principals) or `Nobody` (no one but an
admin). `Visibility.restricted(set)` returns a `ValidationError` for an empty set, so a lookup that found no principal
cannot open a collection; `Visibility.restrictedTo(first, rest*)` cannot be empty. Levels narrow, as before: a
collection under a `Nobody` collection is closed too, and a document's visibility narrows its collection's.

```scala
val hrGroup = PrincipalId.group(3)

// A leaf only HR may query, and one no one but an admin may, whatever is found for its readers
collections.create(CollectionConfig.leaf(CollectionPath.unsafe("hr"), Visibility.restrictedTo(hrGroup)))
collections.create(CollectionConfig.leaf(CollectionPath.unsafe("quarantine"), Visibility.Nobody))

// Readers resolved from a lookup: an empty result is an error here, not a public collection
val readers: Set[PrincipalId] = Set.empty
val closedOrRestricted: Result[CollectionConfig] =
  Visibility.restricted(readers).map(v => CollectionConfig.leaf(CollectionPath.unsafe("payroll"), v))

// Change it later; updatePermissions(path, Set.empty), which made a collection public, is deprecated
collections.updateVisibility(CollectionPath.unsafe("hr"), Visibility.Nobody)

// A document no one but an admin may read, in a collection others may query
searchIndex.ingest(CollectionPath.unsafe("hr"), "draft", Seq.empty, Map.empty, Visibility.Nobody)
```

`rag.ingestWithPermissions`, `rag.moveWithPermissions` and `rag.moveChunksWithPermissions` take a `Visibility` too,
with the metadata given explicitly. `Nobody` is stored as the reserved principal id 0, which no principal has (`PrincipalId(0)` throws), so it needs no
schema change and a search admits no one to it. `Collection.visibility` reads a collection's.

An admin console reads the list, has someone edit it, and saves it later. Pass the `queryableBy` it read as `expected`,
and the save applies only if the list has not changed meanwhile, instead of silently undoing the other change:

```scala
val hrPath = CollectionPath.unsafe("hr")

// Read: queryableBy is what the administrator starts from, and what the save expects to find
val read: Result[Option[Collection]] = collections.get(hrPath)

// Edit, then save
def save(before: Collection, edited: Visibility): String =
  collections.updateVisibility(hrPath, edited, expected = before.queryableBy) match {
    case Right(saved)                => s"saved: ${saved.visibility}"
    case Left(_: VisibilityConflict) => "409: someone else changed it; read it again" // nothing was written
    case Left(other)                 => s"failed: ${other.message}"
  }
```

Read with `get(path)`, not `get(path, userAuth)`, which cuts the list for a non-admin. A list that was changed and changed
back counts as unchanged. A `CollectionStore` that is not `PgCollectionStore` refuses this update with a
`ConfigurationError` until it overrides it.

### Permission Inheritance

Permissions flow down the hierarchy:

```scala
val principals = searchIndex.principals

// Create groups
val employees = principals.getOrCreate(ExternalPrincipal.Group("employees")).toOption.get
val managers = principals.getOrCreate(ExternalPrincipal.Group("managers")).toOption.get

// Parent restricted to employees
collections.create(CollectionConfig(
  path = CollectionPath.unsafe("company"),
  queryableBy = Set(employees),
  isLeaf = false
))

// Child further restricted to managers: it need not list the parent's principals
collections.create(CollectionConfig(
  path = CollectionPath.unsafe("company/executive"),
  queryableBy = Set(managers),
  isLeaf = true
))

// Effective access (considers inheritance): a user needs a principal at every level,
// so only managers who are also employees may query company/executive
collections.effectiveAccess(CollectionPath.unsafe("company/executive"))
// Right(EffectiveAccess.Restricted(levels)): company needs employees, company/executive needs managers

// Cannot loosen permissions
collections.create(CollectionConfig(
  path = CollectionPath.unsafe("company/public"),
  queryableBy = Set.empty,  // Trying to make public
  isLeaf = true
))
// ERROR: Cannot make collection public when parent is restricted
```

### Querying Collections

```scala
val collections = searchIndex.collections

// Get a specific collection
collections.get(CollectionPath.unsafe("confluence/EN"))
// Right(Some(Collection(...)))

// List all collections matching a pattern
collections.list(CollectionPattern.AllDescendants(CollectionPath.unsafe("confluence")))
// Seq(confluence, confluence/EN, confluence/DE, ...)

// Find accessible collections for a user
val userAuth = UserAuthorization.forUser(userId, groups = Set(employeesGroup))
collections.findAccessible(userAuth, CollectionPattern.All)
// Only returns collections the user can access

// List children of a collection
collections.listChildren(CollectionPath.unsafe("confluence"))
// Seq(confluence/EN, confluence/DE, ...)

// Check if user can query a collection: the same answer findAccessible and a search give,
// so a public child of a restricted parent is not queryable by everyone
collections.canQuery(CollectionPath.unsafe("internal"), userAuth)
// Right(true) or Right(false)

// Get collection statistics
collections.stats(CollectionPath.unsafe("confluence/EN"))
// Right(CollectionStats(documentCount = 42, chunkCount = 156, subCollectionCount = 0))
```

`get`, `list`, `countDocuments`, `countChunks` and `stats` without a `UserAuthorization` read everything, so they
belong to trusted code. To answer a user, pass its authorization: a collection it may not query reads as a missing one
(`None`, or the same `ValidationError`), counts include only the documents it may read, and a non-admin sees in
`queryableBy` only its own principals that grant access (as `findAccessible` now returns it), never who else may.

```scala
val path = CollectionPath.unsafe("confluence/EN")
collections.get(path, userAuth)                      // Right(None) when userAuth may not query it
collections.list(CollectionPattern.All, userAuth)    // findAccessible(userAuth, CollectionPattern.All)
collections.countDocuments(path, userAuth)           // only the documents userAuth may read
searchIndex.stats(path, userAuth)                    // collections.stats(path, userAuth)
```

A `CollectionStore` that is not `PgCollectionStore` answers an admin's counts from its plain counts and refuses a
non-admin's with a `ConfigurationError` until it overrides `countDocuments(path, auth)` and `countChunks(path, auth)`.

---

## Documents

### Ingesting with Permissions

Use `ingestWithPermissions` to add documents with access control:

```scala
// Public document (inherits collection permissions)
rag.ingestWithPermissions(
  collectionPath = CollectionPath.unsafe("public-docs"),
  documentId = "doc-1",
  content = "This document is visible to anyone who can query the collection.",
  metadata = Map("source" -> "wiki", "author" -> "john")
)

// Restricted document (only specific users can read)
rag.ingestWithPermissions(
  collectionPath = CollectionPath.unsafe("public-docs"),
  documentId = "confidential-doc",
  content = "This is confidential information.",
  metadata = Map("classification" -> "confidential"),
  readableBy = Set(PrincipalId.user(42), PrincipalId.group(1))
)
```

Ingesting a document id again into the same collection replaces the document there: `PgSearchIndex` deletes its old
chunks and inserts the new ones in one transaction, so a section the new version dropped, or the old version's
`readableBy`, never stays searchable. Ingesting it into another collection adds a second copy and leaves the first
where it was. To move a document, say to a more restricted collection, use `moveWithPermissions` (the same
arguments), which also deletes it from every other collection, in the same transaction:

```scala
rag.moveWithPermissions(
  collectionPath = CollectionPath.unsafe("hr-docs"),
  documentId = "confidential-doc",
  content = "This is confidential information."
)
```

### Pre-chunked documents and raw bytes

To know exactly which chunks were indexed (for a chunk browser or citations), chunk once and hand the chunks in.
`rag.chunk(text)` splits with the pipeline's own chunker; any `DocumentChunk`s with indices `0, 1, 2, ...` will do.
Each chunk's `ChunkMetadata` (headings, offsets, code-block flag, language, source file) is stored in its record's
metadata, and the call returns the ids the `SearchIndex` stored the chunks under, the ids search results carry:

```scala
val chunks = rag.chunk(text)
val indexed: Result[Seq[IndexedChunk]] = rag.ingestChunksWithPermissions(
  collectionPath = CollectionPath.unsafe("public-docs"),
  documentId = "doc-2",
  chunks = chunks,
  metadata = Map("source" -> "wiki")
)
// later: ChunkMetadata.fromRecordMetadata(searchResult.metadata)
```

`moveChunksWithPermissions` takes the same arguments and also deletes the document from every other collection, as
`moveWithPermissions` does.

`ingestBytesWithPermissions(collectionPath, bytes, filename, documentId, metadata, readableBy)` extracts a PDF, DOCX
or other file first, as `ingestBytes` does.

On a `RAG` with a `SearchIndex`, the `ingest*WithPermissions` methods are the only way to ingest. The plain `ingest*`, `sync` and
`refresh` methods return a `ConfigurationError`: what they wrote would belong to no collection, so no permission
query could return it.

Likewise, it searches only through the permission API. Plain `query`, `queryWithAnswer`, `queryWithAnswerStreaming`
and every GraphRAG mode (`queryWithGraphRAG`, and `queryWithGraphRAGMode` in Global, Local or Hybrid) return a
`ConfigurationError`, since they would search every document, or the whole graph, with no permission filter; use
`queryWithPermissions`, `queryWithPermissionsAndAnswer` and `queryWithPermissionsAndAnswerStreaming`.
`clear()` is refused as well: use `searchIndex.clearCollection(path)`, or `dropSchema()` and `initializeSchema()`
to reset everything. `dropSchema()` deletes every document in a collection along with the permission tables, so none
survives without its permissions; rows a plain `PgVectorStore` wrote to the same table, in no collection, are kept.
The collection and principal tables are shared by every `PgSearchIndex` in the database, so `dropSchema()` refuses,
changing nothing, while another index's table still holds documents in a collection: clear those collections first.

### Two-Level Permission Model

Permissions are checked at two levels:

1. **Collection-level (`queryableBy`)**: Controls who can search the collection
2. **Document-level (`readableBy`)**: Fine-grained access within a collection

```
Collection: "hr-docs" (queryableBy: [hr-group])
├── doc-1 (readableBy: [])           ← Anyone in hr-group can read
├── doc-2 (readableBy: [hr-managers]) ← Only HR managers
└── doc-3 (readableBy: [ceo])         ← Only CEO can read
```

**Query Flow:**
1. Filter collections by user's principals (`queryableBy` check)
2. Search within accessible collections, filtering by `readableBy`: vector search (`SearchIndex.query`), keyword
   search (`SearchIndex.keywordQuery`) or both, as the pipeline's fusion strategy says. `PgSearchIndex` finds `topK`
   chunks whenever the user may read that many, [also with an HNSW index](vector-store-pgvector)
3. Fuse the two result lists (RRF or weighted), then rerank if a reranker is configured
4. Return permission-filtered results

`PgSearchIndex.keywordQuery` is PostgreSQL full-text search over the chunks' content, with the `english` text search
configuration; `initializeSchema()` creates its GIN index. A chunk must hold every word of the question, unless
`SearchIndex.PgConfig`'s `keywordSearch` [asks for any or some of them](hybrid-search#which-chunks-a-postgresql-keyword-query-finds).
A word's rarity is then measured over the whole table, not the caller's collections, so it affects the scores of the
chunks a caller may read, never which chunks they may read. A `SearchIndex` of your own without `keywordQuery` serves
only a pipeline configured `.vectorOnly`; a hybrid query on it fails rather than quietly drop the keyword search.

### Deleting Documents

```scala
// Delete a specific document
rag.deleteFromCollection(
  collectionPath = CollectionPath.unsafe("public-docs"),
  documentId = "doc-1"
)

// Delete a document from every collection it is in
rag.deleteDocument("doc-1")

// Clear all documents in a collection (via SearchIndex)
searchIndex.clearCollection(CollectionPath.unsafe("public-docs"))
```

`deleteDocument` returns `Right` only once every chunk of the document is gone, in every collection; if the index
fails, it returns the error.

---

## Querying

### Permission-Filtered Search

```scala
// Query with user permissions
val userAuth = UserAuthorization.forUser(
  userId = PrincipalId.user(42),
  groups = Set(PrincipalId.group(1))
)

val results = rag.queryWithPermissions(
  auth = userAuth,
  collectionPattern = CollectionPattern.All,
  queryText = "What is the vacation policy?",
  topK = Some(10)
)

results.foreach { searchResults =>
  searchResults.foreach { result =>
    println(s"[${result.score}] ${result.id}")
    println(s"  Content: ${result.content.take(100)}...")
    println(s"  Metadata: ${result.metadata}")
  }
}
```

### Query with Answer Generation

```scala
// Requires LLM client to be configured
val rag = RAG.builder()
  .withEmbeddings("openai")
  .withSearchIndex(searchIndex)
  .withLLM(llmClient)  // Add LLM for answer generation
  .build
  .getOrElse(???)

val answer = rag.queryWithPermissionsAndAnswer(
  auth = userAuth,
  collectionPattern = CollectionPattern.AllDescendants(CollectionPath.unsafe("hr")),
  question = "How many vacation days do employees get?",
  topK = Some(5)
)

answer.foreach { result =>
  println(s"Answer: ${result.answer}")
  println(s"Based on ${result.contexts.size} sources")
}
```

### Collection Patterns in Queries

```scala
// Search all collections
rag.queryWithPermissions(auth, CollectionPattern.All, "query")

// Search exact collection
rag.queryWithPermissions(
  auth,
  CollectionPattern.Exact(CollectionPath.unsafe("hr/policies")),
  "query"
)

// Search immediate children of a collection
rag.queryWithPermissions(
  auth,
  CollectionPattern.ImmediateChildren(CollectionPath.unsafe("confluence")),
  "query"
)  // Searches: confluence/EN, confluence/DE, but NOT confluence/EN/archive

// Search all descendants
rag.queryWithPermissions(
  auth,
  CollectionPattern.AllDescendants(CollectionPath.unsafe("confluence")),
  "query"
)  // Searches: confluence, confluence/EN, confluence/EN/archive, etc.
```

---

## BM25 keyword search

`keywordQuery` can rank with BM25 through [pg_textsearch](https://github.com/timescale/pg_textsearch). It is optional
and needs:

- PostgreSQL 17 or later. Many managed PostgreSQL services do not offer this extension.
- pg_textsearch 1.6.1 or later, installed on the server and listed in `shared_preload_libraries`.

```scala

import org.llm4s.rag.permissions.pg.{PgSearchIndex, PgKeywordEngine}
import org.llm4s.security.Secret

val url = "jdbc:postgresql://localhost:5432/postgres"
val user = "postgres"
val password = Secret("example-password")
val bm25 = for {
  base  <- PgSearchIndex.fromJdbcUrl(url, user, password)
  index <- base.withKeywordEngine(PgKeywordEngine.Bm25())
  _     <- index.initializeSchema()
} yield index
```

`initializeSchema()` creates the extension and builds the index over the chunks already stored, so nothing is embedded
again. It fails with a message if the extension is missing or too old; the index never falls back to another ranking.

The first `initializeSchema()` blocks writes to the table while it builds the index, so on a large table run it when
writes can wait. Switching back to `FullText` keeps the BM25 index, and PostgreSQL goes on updating it on every write.
To remove it, drop it by hand: `DROP INDEX idx_<table>_content_bm25`.

A query means what it means in [any-word mode](hybrid-search#which-chunks-a-postgresql-keyword-query-finds): quoted
phrases and `-` exclusions work, and permissions and metadata filters apply inside the query. Scores are higher for
better matches and work with both fusion strategies.

**What scores reveal.** A word's rarity is counted over all chunks in the table, including those the caller may not
read. A score can therefore hint at how common a word is in documents the caller cannot see.

---

## Principal Management

### Creating and Looking Up Principals

```scala
val principals = searchIndex.principals

// Create or get existing principal
val john = principals.getOrCreate(ExternalPrincipal.User("john@example.com"))
val engineering = principals.getOrCreate(ExternalPrincipal.Group("engineering"))

// Batch create
val mapping = principals.getOrCreateBatch(Seq(
  ExternalPrincipal.User("alice@example.com"),
  ExternalPrincipal.User("bob@example.com"),
  ExternalPrincipal.Group("hr")
))

// Lookup without creating
principals.lookup(ExternalPrincipal.User("john@example.com"))
// Right(Some(PrincipalId(42)))

principals.lookup(ExternalPrincipal.User("unknown@example.com"))
// Right(None)

// Reverse lookup
principals.getExternalId(PrincipalId(42))
// Right(Some(ExternalPrincipal.User("john@example.com")))

// List all users
principals.list("user", limit = 100, offset = 0)

// Count groups
principals.count("group")
```

---

## Schema Management

### Initializing the Schema

The schema must be initialized before use:

```scala
import org.llm4s.security.Secret

val searchIndex = PgSearchIndex.fromJdbcUrl(
  jdbcUrl = "jdbc:postgresql://localhost:5432/postgres",
  user = "postgres",
  password = Secret("postgres"),
  vectorTableName = "rag_vectors"
).getOrElse(???)

// Initialize permission tables and indexes
searchIndex.initializeSchema()
```

This creates:
- `llm4s_principals` table for user/group ID mapping
- `llm4s_collections` table for collection hierarchy
- Extends your vectors table with `collection_id` and `readable_by` columns
- GIN indexes for efficient array containment queries

### Migration from Non-Permission RAG

If you have existing vectors without permissions, decide who may read them, create a leaf collection with those
readers, and migrate the vectors into it:

```scala
import org.llm4s.rag.permissions.CollectionPath
import org.llm4s.rag.permissions.pg.PgSchemaManager
import java.sql.DriverManager

val conn = DriverManager.getConnection(jdbcUrl, user, password)

// After searchIndex.initializeSchema() and
// searchIndex.collections.create(CollectionConfig.restrictedLeaf(CollectionPath.unsafe("legacy"), readers))
PgSchemaManager.runFullMigration(conn, "vectors", into = CollectionPath.unsafe("legacy")).foreach { stats =>
  println(s"Migrated ${stats.vectorsMigrated} vectors into collection ${stats.collectionId}")
  println(s"Skipped ${stats.vectorsSkipped} rows ingested with permissions that had lost their collection")
}

conn.close()
```

This:
1. Creates permission tables
2. Adds `collection_id` and `readable_by` columns to your vectors table
3. Moves every vector in no collection into `legacy`, which must already exist and be a leaf

It never picks a collection for you. `PgSchemaManager.createDefaultCollection(conn)` creates a public `default`
collection, for vectors anyone may read. A row `PgSearchIndex.ingest` wrote that lost its collection (`dropSchema` in llm4s
1.0 kept such rows and dropped their permissions) is never migrated: nothing records who could read it,
so it stays in no collection, where no permission query returns it, and is counted in `vectorsSkipped`. Delete those
rows yourself once you have checked them. Running the migration again is safe.

---

## Complete Example

Here's a complete example showing a multi-tenant document system:

```scala
import org.llm4s.config.Llm4sConfig
import org.llm4s.model.ModelRegistryService
import org.llm4s.rag.RAG
import org.llm4s.rag.RAG.RAGConfigOps
import org.llm4s.rag.permissions._
import org.llm4s.rag.permissions.pg.PgSearchIndex
import org.llm4s.security.Secret

object MultiTenantRAGExample extends App {

  given ModelRegistryService = Llm4sConfig.modelRegistryService().toOption.get

  // 1. Setup
  val searchIndex = PgSearchIndex.fromJdbcUrl(
    "jdbc:postgresql://localhost:5432/postgres",
    "postgres", Secret("postgres"), "vectors"
  ).getOrElse(throw new RuntimeException("Failed to create SearchIndex"))

  searchIndex.initializeSchema()

  val principals = searchIndex.principals
  val collections = searchIndex.collections

  // 2. Create users and groups
  val john = principals.getOrCreate(ExternalPrincipal.User("john@acme.com")).toOption.get
  val alice = principals.getOrCreate(ExternalPrincipal.User("alice@acme.com")).toOption.get
  val engineering = principals.getOrCreate(ExternalPrincipal.Group("engineering")).toOption.get
  val hr = principals.getOrCreate(ExternalPrincipal.Group("hr")).toOption.get

  // 3. Create collection hierarchy
  //    acme (parent, all employees)
  //    ├── acme/engineering (engineering group)
  //    │   └── acme/engineering/secrets (restricted)
  //    └── acme/hr (hr group)

  collections.create(CollectionConfig(
    path = CollectionPath.unsafe("acme"),
    queryableBy = Set(engineering, hr),  // All employees
    isLeaf = false
  ))

  collections.create(CollectionConfig.restrictedLeaf(
    CollectionPath.unsafe("acme/engineering"),
    Set(engineering)
  ))

  collections.create(CollectionConfig.restrictedLeaf(
    CollectionPath.unsafe("acme/hr"),
    Set(hr)
  ))

  // 4. Build RAG
  val rag = RAG.builder()
    .withEmbeddings("openai")
    .withSearchIndex(searchIndex)
    .build
    .getOrElse(throw new RuntimeException("Failed to build RAG"))

  // 5. Ingest documents
  rag.ingestWithPermissions(
    CollectionPath.unsafe("acme/engineering"),
    "api-docs",
    "Our REST API uses OAuth 2.0 for authentication...",
    metadata = Map("type" -> "documentation")
  )

  rag.ingestWithPermissions(
    CollectionPath.unsafe("acme/hr"),
    "vacation-policy",
    "Employees receive 20 days of paid vacation per year...",
    metadata = Map("type" -> "policy")
  )

  // Secret document only Alice can read
  rag.ingestWithPermissions(
    CollectionPath.unsafe("acme/hr"),
    "salary-data",
    "Confidential salary information...",
    readableBy = Set(alice)  // Only Alice can read
  )

  // 6. Query as different users
  val johnAuth = UserAuthorization.forUser(john, Set(engineering))
  val aliceAuth = UserAuthorization.forUser(alice, Set(hr))

  println("=== John (Engineering) searching 'vacation' ===")
  rag.queryWithPermissions(johnAuth, CollectionPattern.All, "vacation policy").foreach { results =>
    if (results.isEmpty) println("No results (no access to HR docs)")
    else results.foreach(r => println(s"Found: ${r.id}"))
  }

  println("\n=== Alice (HR) searching 'vacation' ===")
  rag.queryWithPermissions(aliceAuth, CollectionPattern.All, "vacation policy").foreach { results =>
    results.foreach(r => println(s"Found: ${r.id}"))
  }

  println("\n=== Alice searching 'salary' ===")
  rag.queryWithPermissions(aliceAuth, CollectionPattern.All, "salary").foreach { results =>
    results.foreach(r => println(s"Found: ${r.id} (secret doc visible to Alice)"))
  }

  // 7. Cleanup
  rag.close()
  searchIndex.close()
}
```

---

## Best Practices

### Collection Design

1. **Use meaningful hierarchy**: `{org}/{department}/{project}` or `{source}/{category}`
2. **Keep paths short**: Deep nesting increases permission check overhead
3. **Plan for growth**: Use parent collections for organizational units
4. **Document your structure**: Create a diagram of your collection hierarchy

### Permission Design

**The write API is trusted.** Permissions apply to reads only: `ingestWithPermissions`, `deleteFromCollection`,
`clearCollection`, `collections.create`, `updatePermissions` and `delete`, and `principals.delete` take no
`UserAuthorization`, and `RAG.deleteDocument(docId)` deletes the id from every collection. Call them only from code
that has already decided the caller may write, never with a value a user chose. This stays so in 1.x: llm4s has no
writer model to check a write against, and an authorization the same caller supplies would authorise nothing.
`RAG.stats` is refused on a permissioned RAG, since the shared table's totals count every collection; use
`searchIndex.stats(path, auth)` for a user, or `searchIndex.stats(path)` in trusted code. External
ids are compared as written (`John@x.com` and `john@x.com` are two principals): normalise them before
`getOrCreate`, and use either application-chosen or store-assigned ids, not both.

1. **Prefer groups over users**: Easier to manage at scale
2. **Use empty `queryableBy` for public**: More efficient than listing all users
3. **Reserve `readableBy` for exceptions**: Most docs should inherit from collection
4. **Validate early**: Check permissions before expensive operations

### Performance

1. **Use batch operations**: `getOrCreateBatch` for multiple principals
2. **Create indexes**: The schema manager creates GIN indexes automatically
3. **Limit pattern scope**: Use specific patterns instead of `All` when possible
4. **Monitor collection sizes**: Large collections may need partitioning

---

## API Reference

### SearchIndex Trait

```scala
trait SearchIndex {
  def principals: PrincipalStore
  def collections: CollectionStore

  def query(
    auth: UserAuthorization,
    collectionPattern: CollectionPattern,
    queryVector: Array[Float],
    topK: Int = 10,
    additionalFilter: Option[MetadataFilter] = None
  ): Result[Seq[ScoredRecord]]

  // Full-text search under the same permission filter; the default fails (no keyword search)
  def keywordQuery(
    auth: UserAuthorization,
    collectionPattern: CollectionPattern,
    queryText: String,
    topK: Int = 10,
    additionalFilter: Option[MetadataFilter] = None
  ): Result[Seq[KeywordSearchResult]]

  def ingest(
    collectionPath: CollectionPath,
    documentId: String,
    chunks: Seq[ChunkWithEmbedding],
    metadata: Map[String, String] = Map.empty,
    readableBy: Set[PrincipalId] = Set.empty
  ): Result[Seq[String]]  // the stored ids, one per chunk

  def moveDocument(
    collectionPath: CollectionPath,
    documentId: String,
    chunks: Seq[ChunkWithEmbedding],
    metadata: Map[String, String] = Map.empty,
    readableBy: Set[PrincipalId] = Set.empty
  ): Result[Seq[String]]  // ingest, deleting the document from every other collection

  def deleteDocument(collectionPath: CollectionPath, documentId: String): Result[Long]
  def deleteDocumentFromAllCollections(documentId: String): Result[Long]
  def clearCollection(collectionPath: CollectionPath): Result[Long]
  def stats(collectionPath: CollectionPath): Result[CollectionStats]
  def initializeSchema(): Result[Unit]
  def dropSchema(): Result[Unit]  // a reset: deletes every document in a collection
  def close(): Unit
}
```

### RAG Permission Methods

```scala
class RAG {
  def searchIndex: Option[SearchIndex]
  def hasPermissions: Boolean

  def queryWithPermissions(
    auth: UserAuthorization,
    collectionPattern: CollectionPattern,
    queryText: String,
    topK: Option[Int] = None
  ): Result[Seq[RAGSearchResult]]

  def queryWithPermissionsAndAnswer(
    auth: UserAuthorization,
    collectionPattern: CollectionPattern,
    question: String,
    topK: Option[Int] = None
  ): Result[RAGAnswerResult]

  def ingestWithPermissions(
    collectionPath: CollectionPath,
    documentId: String,
    content: String,
    metadata: Map[String, String] = Map.empty,
    readableBy: Set[PrincipalId] = Set.empty
  ): Result[Int]

  def moveWithPermissions(
    collectionPath: CollectionPath,
    documentId: String,
    content: String,
    metadata: Map[String, String] = Map.empty,
    readableBy: Set[PrincipalId] = Set.empty
  ): Result[Int]

  def ingestChunksWithPermissions(
    collectionPath: CollectionPath,
    documentId: String,
    chunks: Seq[DocumentChunk],
    metadata: Map[String, String] = Map.empty,
    readableBy: Set[PrincipalId] = Set.empty
  ): Result[Seq[IndexedChunk]]

  def moveChunksWithPermissions(
    collectionPath: CollectionPath,
    documentId: String,
    chunks: Seq[DocumentChunk],
    metadata: Map[String, String] = Map.empty,
    readableBy: Set[PrincipalId] = Set.empty
  ): Result[Seq[IndexedChunk]]

  def ingestBytesWithPermissions(
    collectionPath: CollectionPath,
    content: Array[Byte],
    filename: String,
    documentId: String,
    metadata: Map[String, String] = Map.empty,
    readableBy: Set[PrincipalId] = Set.empty
  ): Result[Int]

  def deleteFromCollection(
    collectionPath: CollectionPath,
    documentId: String
  ): Result[Long]
}
```

---

## Troubleshooting

### Common Issues

**"Collection not found" error**
- Ensure the collection exists before ingesting
- Use `ensureExists` to create parent hierarchy automatically

**"Cannot make collection public when parent is restricted"**
- A child of a restricted collection must be restricted too
- Give the child its own `queryableBy` (any principals: a user still needs the parent's as well), or make the parent public

**"... is a leaf holding documents"**
- A collection with children holds no documents, so a leaf that holds some cannot be given a child
- Clear the leaf first (`clearCollection`), or create the new collection elsewhere

**"SearchIndex required" error**
- Call `.withSearchIndex(index)` when building RAG
- Ensure the SearchIndex is created and initialized

**Empty search results**
- Check that the user has access to the collection (`canQuery`)
- Verify documents have matching `readableBy` permissions
- Confirm the collection pattern includes the target collection

### Debugging Tips

```scala
// Check user's accessible collections
collections.findAccessible(userAuth, CollectionPattern.All).foreach { accessible =>
  println(s"User can access: ${accessible.map(_.path.value)}")
}

// Check effective access
collections.effectiveAccess(path).foreach {
  case EffectiveAccess.Public             => println("Collection is public")
  case EffectiveAccess.Restricted(levels) =>
    levels.foreach(l => println(s"${l.path.value} needs one of: ${l.anyOf.map(_.value)}"))
  case EffectiveAccess.Nobody             => println("Only an admin may query it")
}

// Verify collection exists and is a leaf
collections.get(path).foreach {
  case Some(c) => println(s"Collection ${c.path.value}: isLeaf=${c.isLeaf}")
  case None => println("Collection not found")
}
```

---

## Next Steps

- **[Vector Store Guide](vector-store)** - Learn about the underlying vector storage
- **[RAG Evaluation Guide](rag-evaluation)** - Measure and improve RAG quality
- **[Examples Gallery](/examples/#embeddings)** - See more RAG examples
