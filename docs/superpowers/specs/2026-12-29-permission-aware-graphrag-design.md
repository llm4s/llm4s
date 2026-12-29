# Permission-aware GraphRAG retrieval

Follow-up to [#2980](https://github.com/llm4s/llm4s/issues/2980) and the permission work left open by
[`2026-12-23-graph-name-lookup-design.md`](2026-12-23-graph-name-lookup-design.md). Graph construction, updates,
and deletions are already wired in `RAG` (#3551). What remains is letting a caller with a `SearchIndex` run
GraphRAG without reading documents they are not allowed to see.

## Problem

Today `RAG.graphRAGAllowed` refuses every GraphRAG query whenever a `SearchIndex` is configured. All three modes
(`Global`, `Local`, `Hybrid`) read the whole graph and community summaries without a principal or collection filter,
and `Hybrid` runs an unscoped vector search.

Opening `Local` retrieval is not just a matter of filtering `GraphStore` results after `loadAll` or checking
`DocumentProvenance.sources(node)` for one readable id:

- `DocumentProvenance` records `_llm4s_sources` at the element level (a `Set[String]` of document ids on each `Node`
  and `Edge`), not per property. When `EntityLinker` merges same-name nodes across documents, properties from a
  restricted document land on the same `Node` alongside a public source id. `GraphStore.removeDocument` also leaves a
  kept node's remaining properties untouched when one source is removed. Showing the whole node whenever the caller
  can read one of its sources would leak facts from the other sources.
- Community summaries mix nodes, edges, and text across many documents into one cached string, so a summary cannot
  be filtered per caller at query time without provenance per summary or per-scope summaries.
- `GraphStore.findByName` (`#2985`) applies `limit` per name. Filtering permissions after the lookup would let
  restricted nodes fill the `limit` and hide readable matches.

## Scope for the first slice

Start with **local entity and neighbour retrieval** only (`GraphRAGMode.Local` / a scoped local lookup). Keep
`Global`, community summaries, and `Hybrid` out of the first slice and keep the existing refusal on any path that
still reads the whole graph or un-scoped summaries.

## Visibility rules

1. **Readable source documents.** A document's readability comes from the RAG permission rules (`UserAuthorization`
   over accessible collections via `CollectionStore` and per-document `readable_by`, with `auth.isAdmin` bypassing
   per-document `readable_by`).
2. **Nodes and merged properties.** An element is visible only through a readable source. When a node has
   multiple sources in `_llm4s_sources`, do not expose merged properties whose source cannot be verified as readable
   to the caller.
   - Untracked elements (`!DocumentProvenance.isTracked`, written outside document ingestion) have no source to check
     and stay hidden from normal callers, reserved for an explicit admin path (`auth.isAdmin`).
3. **Edges.** An edge is returned only when the caller can read a verifiable source of the edge **and** both its
   `source` and `target` nodes are visible under the same rules. Returning an edge to a hidden neighbour leaks that
   endpoint's id and existence.
4. **External query-time authorizer (#4288).** If a query-time external authorizer hook is configured on `RAG` and the
   graph retrieval path cannot evaluate it on the candidate documents, fail closed and refuse the query rather than
   returning unfiltered graph results.

## Filtering inside the store before `LIMIT`

As noted in `2026-12-23-graph-name-lookup-design.md`, permission checks must never sit inside `NameLookup` or
`GraphFilter` where an unaware store could ignore the field and return everything:

- Add explicit scoped read methods on `GraphStore` (for seed name lookup and 1-hop neighbour retrieval) whose
  default implementations return a `Left`, failing closed on stores that do not enforce permissions.
- Keep `llm4s-knowledgegraph` independent of `llm4s-rag-core`: `knowledgegraph` and `knowledgegraph-postgres`
  do not depend on `rag-core`, while `rag-core` depends on `knowledgegraph`. The `GraphStore` SPI should take a plain
  provenance/visibility scope (or a small predicate/source filter) rather than `SearchIndex` or `UserAuthorization`
  directly; `RAG` resolves the caller's collection and principal rules from `SearchIndex`.
- In `PostgresGraphStore`: populate `kg_node_sources` and `kg_edge_sources` during `upsertNode`, `upsertEdge`,
  `upsertAll`, and `removeDocument` (the tables and indexes already exist in schema V1). In scoped queries, apply
  the source visibility check in SQL **before** `LIMIT` and at every neighbour hop so restricted elements never
  consume result slots.

## First code slice and test plan

Once these rules are settled, the first code PR will wire one local neighbour retrieval end-to-end:

1. Populate `kg_node_sources` and `kg_edge_sources` in `PostgresGraphStore`.
2. Add the scoped seed + neighbour lookup on `GraphStore` (default `Left`, implemented in `InMemoryGraphStore` /
   `PostgresGraphStore`) and wire local permission-filtered retrieval into `GraphRAG` / `RAG`, leaving global and
   un-scoped modes gated.
3. Add an offline test where a visible seed node has two neighbours: one from a readable document and one from a
   restricted document. Assert that the scoped lookup returns only the readable neighbour and its connecting edge,
   and with `limit = 1` still returns the readable neighbour rather than slicing after an unfiltered `LIMIT`.

## Open questions for review

1. **Multi-source merged nodes (`_llm4s_sources = [publicDoc, secretDoc]`).** When a caller can read `publicDoc`
   but not `secretDoc`, should v1 withhold the merged properties on that node (or restrict to elements where every
   source is readable until per-property provenance exists)? Requiring all sources to be readable is the safest rule
   with zero leakage, while withholding unverified properties keeps the node itself discoverable when shared across
   collections.
2. **Store-boundary representation of document access.** `PostgresGraphStore` and `PgSearchIndex` can share one
   Postgres database, while `InMemoryGraphStore` runs with no database. Passing resolved allowed document ids (or a
   collection/principal predicate pushed down in Postgres when both share a schema) avoids adding a `rag-core`
   dependency to `knowledgegraph`. Confirming which signature you prefer on `GraphStore` before implementation will
   keep the first code PR small.
