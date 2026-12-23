# Finding graph entities by name

First slice of phase 2 of [#2985](https://github.com/llm4s/llm4s/issues/2985). It covers the lookup only. The pgvector
column, the summary table and permissions ([#2980](https://github.com/llm4s/llm4s/issues/2980)) come later.

## Problem

`GraphQAPipeline` has to find the entities of a question in the graph. `GraphStore` can't search by name, so the
pipeline reads the whole graph for every question.

## Proposal

`GraphStore` gets one new method, `findByName(lookup: NameLookup): Result[Seq[Node]]`. A `NameLookup` has a text and a
limit, and can get more fields later.

- A node matches when its name has all the words of the text. Case and order don't matter, so "corp acme" finds "Acme
  Corp".
- Punctuation separates words, so "node" finds "Node.js".
- Names with fewer words come first, then by id.
- The `name` and `title` properties are searched. A node that has neither is found by its id.

## Language

The issue suggests full-text search. I tried some names on PostgreSQL 16.4:

- `english` is wrong for names. "The Who" has no words left, and "Boeing" becomes "boe".
- `simple` is better, but it reads "Node.js" as a host name and "-800" in "Boeing 737-800" as a negative number. So
  "node" and "800" find nothing.

I'd rather split the names in our own code and store the words in a `text[]` column on `kg_nodes`, with a GIN index.
This needs no extension, and all stores give the same results.

## Other stores

The default reads the graph page by page and keeps only the best `limit` nodes. Memory is bounded, time is not. Graph
QA already reads everything today, so it doesn't get slower.

In a test with 200,000 nodes in Postgres, reading all of them took about 440 ms, and a query with the index less than
1 ms.

The in-memory and JSON stores search the nodes they hold. Neo4j uses the default for now.

## Upgrade

The Postgres schema goes from version 1 to 2. Opening an old one adds the column, fills it and creates the index in
one transaction. The database user needs the right to alter the table.

## Permissions

The lookup is one SQL statement, so a permission check can be added before the `LIMIT`. The caller's access can be a
new field of `NameLookup`.

## Tests

The cases go into `GraphStoreContract`, so every store runs them. Postgres also gets tests for the upgrade and for the
use of the index.

## Not in this slice

- `GraphQAPipeline` keeps its own search for now. It also matches other string properties, which needs a decision
  first.
- Typos, prefixes, and languages written without spaces.

## Questions

1. Is a `text[]` column OK instead of full-text search?
2. Should `title` count as a name? Graph QA uses it, `EntityLinker` doesn't.
