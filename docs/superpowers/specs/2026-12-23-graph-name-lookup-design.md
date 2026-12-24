# Finding graph entities by name

First slice of phase 2 of [#2985](https://github.com/llm4s/llm4s/issues/2985). It covers the lookup only. The pgvector
column, the summary table and permissions ([#2980](https://github.com/llm4s/llm4s/issues/2980)) come later.

## Problem

`GraphQAPipeline` has to find the entities of a question in the graph. `GraphStore` can't search by name, so the
pipeline reads the whole graph for every question.

## Proposal

`GraphStore` gets one new method, `findByName(lookup: NameLookup): Result[Seq[Seq[Node]]]`. A `NameLookup` has one or
more names and a limit per name. The result has one list of nodes per name, in the same order.

- A node matches when its name has all the words of the text. Case and order don't matter, so "corp acme" finds "Acme
  Corp".
- A word is a run of letters, marks and digits. Everything else separates words, so "node" finds "Node.js".
- Only the first 200 characters of a word count, in the names and in the text. PostgreSQL can't index a word above 2,712
  bytes, and 200 characters are at most 800 bytes. Without this rule one very long name would block the upgrade.
- Names with fewer words come first, then by id.
- The `name` and `title` properties are searched, with the keys in any case, as Graph QA does. A node that has neither
  is found by its id.
- A node with both has the words of both put together. A text can match one word from each, and "fewer words" counts
  both.
- A text without words, such as "???", finds nothing.
- Both Unicode forms of "é" match, because names are normalized to NFC first. "Cafe" doesn't find "Café". Dropping all
  marks would break names in languages like Hindi, where vowels can be marks.

## Language

The issue suggests full-text search. I tried some names on PostgreSQL 16.4:

- `english` is wrong for names. "The Who" has no words left, and "Boeing" becomes "boe".
- `simple` is better, but it reads "Node.js" as a host name and "-800" in "Boeing 737-800" as a negative number. So
  "node" and "800" find nothing.

So the names are split in our own code, and the words are stored in a `text[]` column on `kg_nodes`, with a GIN index.
This needs no extension, and all stores give the same results.

## Other stores

The default reads the graph page by page, once for all the names, and keeps only the best `limit` nodes per name.

- On a store that overrides `queryPage`, only one page is in memory at a time. Time is not bounded.
- The default `queryPage` runs the full `query` for every page. On a store that doesn't override it, each page loads the
  whole graph, and the time is pages x graph size. The Scaladoc will say this, and that such a store should override
  `findByName`.

Graph QA can pass all the names of a question in one lookup. That is one read of the graph, the same as today.

In a test with 200,000 nodes in Postgres, reading all of them took about 440 ms. With the index, one name took less
than 1 ms, and so did five names in one query.

The in-memory and JSON stores search the nodes they hold. Neo4j uses the default for now.

## Upgrade

The Postgres schema goes from version 1 to 2 when a new build opens it. This takes two transactions:

1. Add the column as `NOT NULL DEFAULT '{}'`, and drop the default in the same transaction.
2. Fill the column page by page, create the index and write the new version.

I tried this with 200,000 nodes. It took 10 to 12 seconds, and no statement took longer than 1 second. A reader that ran
at the same time never waited more than 4 ms. In a single transaction it took 9 seconds, and the reader had to wait all
that time.

- **Old builds that are still running.** After step 1 their node writes fail, because they don't fill the column.
  PostgreSQL checks `NOT NULL` before `ON CONFLICT`, so this is true for existing nodes too. No node is left with
  missing or old words. Reads still work. To write nodes again, the instance needs the new build. `removeDocument`
  deletes edges before it rewrites the nodes it keeps, so on an old build it can stop half-way, until it is run again on
  a new build. The PR with the code adds a migration note about this.
- **Timeouts.** `callTimeout` is per statement, so it doesn't have to cover the whole upgrade. If step 1 can't lock the
  table in time, opening is a `Left` and nothing has changed. If step 2 fails, the next open runs it again. Another new
  instance that opens during the upgrade waits, and is a `Left` after `callTimeout`.
- **Large graphs.** Creating the index is one statement. On a much larger graph it can take longer than `callTimeout`
  (30 seconds by default), and then step 2 fails on every open. That open needs a higher `callTimeout`.
- **New splitting rules.** They are a new schema version, which fills a new column and drops the old one. An older build
  then can't write words made with the old rules.

The database user needs the right to alter the table.

## Permissions

The lookup is one SQL statement, so a permission check can be added before the `LIMIT`.

The caller's access must never be ignored. If it were a new field of `NameLookup`, a store that doesn't know the field
would return everything. So it gets its own method, and the default of that method is a `Left`.

`PostgresGraphStore` doesn't write `kg_node_sources` yet. The permission check needs that first.

## Tests

The cases go into `GraphStoreContract`, so every store runs them. One of them is a very long word. Postgres also gets
tests for the upgrade, with a very long name in the graph, for a write from an old build after it, and for the use of
the index.

## Not in this slice

- `GraphQAPipeline` keeps its own search for now. It also matches other string properties, which needs a decision
  first.
- Typos, prefixes, and languages written without spaces.
