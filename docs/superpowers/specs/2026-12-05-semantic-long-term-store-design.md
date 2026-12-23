# Semantic search in the long-term store

[#2771](https://github.com/llm4s/llm4s/issues/2771). A follow-up to the shared Postgres `LongTermStore`
([#2453](https://github.com/llm4s/llm4s/issues/2453), `2026-11-22-postgres-long-term-store-design.md`), whose Decision 5
left semantic search out because the SPI carried no embedder, vector or score. This document settles the issue's open
questions; the code is `StoreIndex` and `LongTermStore.semanticSearch` in `llm4s-agent`, `PostgresCheckpointer.longTermStore(limits, index)`
in `llm4s-agent-checkpoint-postgres`, and the semantic cases of `LongTermStoreContract` in `llm4s-agent-testkit`.

## Intent

An agent service on several machines recalls long-term items - `/memories/` files and anything else kept by
`(Namespace, key)` - by meaning, from the store it already shares, as LangGraph Platform's `Store` does when it is
configured with an embedding model and the fields to index.

## Decisions

1. **The store embeds, given a `StoreIndex`; the caller passes text.** `StoreIndex(provider, model, fields)` names
   core's `EmbeddingProvider`, the `EmbeddingModelConfig` and the top-level fields of an item embedded (every string of
   the value with none). A store is opened with one - `InMemoryLongTermStore(index)`,
   `postgres.longTermStore(limits, index)` - as it is opened with its limits, and every machine is given the same.
   - *Rejected: the caller passes vectors.* A vector per write would have to travel through `modify`'s `StoreChange`,
     decided inside the transaction, and through every backend over the store (`StoreFileBackend`): SPI surface on
     every write path for something only a search needs.
   - *Rejected: an embedder of the SPI's own.* Core's `EmbeddingProvider` already is that function, with every
     provider, `CachedEmbeddingClient` and tracing (`EmbeddingClient`) behind it; queries are embedded as
     `InputPurpose.Query` and items as `Document`.

2. **A method of its own: `semanticSearch(ns, query, limit): Result[Listing[ScoredEntry]]`.** Its results carry a
   score, so they are not `search`'s `StoreEntry`; and `search`'s contract - a match each store documents - stays as it
   is. `ScoredEntry(entry, score)` is the cosine similarity of the item's text to the query's; results are best first,
   ties in key order (`LongTermStore.KeyOrder`), at most `limit`, truncated saying so. The trait's default answers that
   the store has no semantic index (a `ValidationError`), as `deleteNamespace` answers for a store that cannot: a store
   of your own still compiles, and the in-memory store implements all of it.

3. **Embedded lazily, at search; kept until the text or the model changes.** A `modify` change runs in a transaction
   that holds the namespace's lock and must not block, so a write never calls the provider. A search reads the
   namespace and its kept vectors in one snapshot, embeds - outside any transaction, in batches of 64 - every item whose
   kept vector does not embed its current text with this index's model, writes each new vector in a short transaction
   of its own, and ranks. A vector is kept with the SHA-256 of the text it embeds (written as ASCII JSON, so two texts
   never share one) and the model as `name/dimensions`: an edit, a renamed model or new dimensions embed again, and a
   vector of a text no longer current is never used. An item with no text in the indexed fields is not indexed and no
   semantic search returns it.
   - The vectors' write is a cache's: it is skipped for an item deleted since the read, and if it fails the search still
     answers and the next one embeds those items again. Two machines searching at once may both embed an item; the
     later write wins, and both vectors embed the same text with the same model.
   - *Rejected: embedding after the write commits.* Every write would wait on the provider, a failed embedding would
     leave the write done and the index behind with nothing to repair it, and the first search would need the lazy
     path anyway for items written before the index existed.
   - The cost is the first search after many writes, which embeds them all; a namespace is bounded by `StoreLimits`
     (1000 items by default).

4. **Storage: a table beside the items, no `pgvector`; ranked in the JVM.** Schema version 12 adds
   `checkpoint_store_vectors (namespace_id, item_key, text_digest, model, vector bytea)`, keyed as its item is and
   deleted with it by a cascading foreign key - so `delete`, `deleteNamespace` and `deleteTenant` need no change. The
   vector is big-endian 4-byte floats. A search ranks the whole namespace exactly (cosine) in the JVM, as the in-memory
   store does, so the two stores answer alike, and the contract can hold both to one ranking.
   - *Rejected: a `pgvector` column and index, sharing `PostgresVectorHelpers`.* The checkpointer's migration runs
     for every user of the checkpointer; requiring the extension there would break every database without it, for a
     feature most services do not use. A `vector(n)` column also fixes one dimension per table, where a model change
     here only re-embeds. An approximate index (HNSW) would rank differently from the in-memory store, and a bounded
     namespace does not need one. `PostgresVectorHelpers` stays where `llm4s-rag` and `llm4s-memory-postgres` use it.
   - In memory, vectors are kept per namespace and key, removed with their item, namespace or tenant, and replaced
     under the store's lock only for items whose text is still the one embedded.

5. **The contract pins semantic results with a deterministic provider.** `LongTermStoreContract.WordEmbedder`
   counts, for each word of a vocabulary, its occurrences in the text, so cosine scores are exact and offline. A store
   opts in with `newIndexedStore(limits, index)` (default `None`); the cases check the ranking and tie order, the
   limit, copies, the fields embedded, items with no text left out, each item embedded once - by no `sibling` either -
   and again only when its text changes, namespaces and tenants apart, deletes taking vectors with them, the query's
   and limit's bounds, and a provider's failure or wrong answer (count or dimensions) as a `Left`. Every store, indexed
   or not, is checked to refuse without an index. `InMemoryLongTermStore` passes it in the testkit's tests and the
   Postgres store in `modules/it` (`@Docker`), where a model change re-embedding and the vector rows are checked too.

6. **Encryption: refused.** `EncryptingLongTermStore.semanticSearch` refuses, whatever it wraps. The inner store's
   index would embed ciphertext; and a vector of the plaintext, kept beside the sealed value, would give it away (an
   embedding can be inverted to much of its text, #2449). A service that needs both keeps semantic memory in
   `SemanticMemoryMiddleware` over a store it trusts with the plaintext.

7. **The keyword `search` is unchanged.** It still reads the namespace in the JVM so that both stores match byte for
   byte; moving it into SQL would change its match (collation, case folding), which the contract pins. Out of scope here.

## Out of scope

- A tool or middleware that calls `semanticSearch` for an agent; `StoreFileBackend` does not use it.
- A minimum score, filters on fields, or a hybrid of keyword and semantic matches.
- A SQLite `LongTermStore`: the contract's semantic cases are there for it.
