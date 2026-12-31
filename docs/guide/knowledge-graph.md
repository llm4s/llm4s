---
layout: page
title: Knowledge Graph
description: "Build, store and query a knowledge graph in Scala, extract relationships from documents, and answer questions with graph context."
search_title: "Knowledge graphs in Scala with LLM4S"
parent: RAG and Data
grand_parent: User Guide
nav_order: 306
type: guide
module: [llm4s-knowledgegraph, llm4s-knowledgegraph-neo4j, llm4s-knowledgegraph-postgres]
---

# Knowledge Graph

Use `llm4s-knowledgegraph` when your application needs to follow relationships between entities. For example, a graph can answer who Bob reports to and where his manager works by following two directed edges. You can build the graph yourself or extract entities and relationships from text with a model.

## Installation

Add the graph module using the same `llm4sVersion` as your other LLM4S dependencies. The `llm4s-rag` module already brings in `llm4s-knowledgegraph`. See [Installation](../getting-started/installation#optional-dependencies) for version setup.

```sbt
libraryDependencies += "org.llm4s" %% "llm4s-knowledgegraph" % llm4sVersion
```

Add this dependency if you use `Neo4jGraphStore`.

```sbt
libraryDependencies += "org.llm4s" %% "llm4s-knowledgegraph-neo4j" % llm4sVersion
```

Add this dependency if you use `PostgresGraphStore`.

```sbt
libraryDependencies += "org.llm4s" %% "llm4s-knowledgegraph-postgres" % llm4sVersion
```

## Build and query a graph

A `Node` has an ID, a label and optional JSON properties. A directed `Edge` has source and target node IDs, a relationship type and optional JSON properties. A `Graph` is an immutable collection of nodes and edges. `GraphStore` provides operations to update and query stored graphs.

This example uses a subset of the company graph from `InMemoryKnowledgeGraphExample`. Insert the nodes before inserting edges. The example needs no model, API key or database.

```scala
import org.llm4s.knowledgegraph.{Edge, Graph, Node}
import org.llm4s.knowledgegraph.storage.{
  Direction, GraphFilter, GraphStore, InMemoryGraphStore, JsonGraphStore, TraversalConfig
}
import org.llm4s.types.Result
import java.nio.file.Path

def companyStore(): Result[GraphStore] = {
  val store = new InMemoryGraphStore()
  for {
    _ <- store.upsertNode(Node("alice", "Person", Map("role" -> ujson.Str("Manager"))))
    _ <- store.upsertNode(Node("bob", "Person", Map("role" -> ujson.Str("Engineer"))))
    _ <- store.upsertNode(Node("acme", "Organization"))
    _ <- store.upsertEdge(Edge("bob", "alice", "REPORTS_TO"))
    _ <- store.upsertEdge(Edge("alice", "acme", "WORKS_AT"))
  } yield store
}

def inspectCompany(store: GraphStore): Result[(Seq[String], Seq[String], Graph)] =
  for {
    reports <- store.getNeighbors("alice", Direction.Incoming)
    reachable <- store.traverse("bob", TraversalConfig(maxDepth = 2, direction = Direction.Outgoing))
    engineers <- store.query(
      GraphFilter(nodeLabel = Some("Person"), propertyKey = Some("role"), propertyValue = Some("Engineer"))
    )
  } yield (
    reports.filter(_.edge.relationship == "REPORTS_TO").map(_.node.id),
    reachable.map(_.id),
    engineers
  )

def saveAndReload(store: GraphStore, file: Path): Result[Graph] =
  for {
    graph <- store.loadAll()
    _ <- new JsonGraphStore(file).save(graph)
    loaded <- new JsonGraphStore(file).load()
  } yield loaded
```

- `getNeighbors` returns pairs of connecting edges and neighbouring nodes. `Direction.Incoming` follows edges towards the current node, `Outgoing` follows edges away from it, and `Both` includes either direction. Alice's direct report is Bob.
- `traverse` visits nodes breadth-first. With `maxDepth = 2` and outgoing edges, the example returns Bob, Alice and Acme in that order. The start node counts as depth zero. Set `visitedNodeIds` to exclude nodes already visited.
- `query` returns a subgraph. The label and property filters select nodes, and the returned edges connect those selected nodes. Set `relationshipType` to narrow the edges further. The engineer subgraph contains Bob and no edges.

Run the full sample from the repository root.

```bash
sbt "samples/runMain org.llm4s.samples.knowledge.InMemoryKnowledgeGraphExample"
```

Use `InMemoryGraphStore` for a graph that lives in the current process. Use `JsonGraphStore` to keep a graph in a local file. For the round trip above, pass a path in an existing directory. Loading a missing file returns an empty graph without creating the file. An existing empty file fails to parse because it contains no JSON.

Use `Neo4jGraphStore` when the graph should live in a Neo4j database that multiple application instances can access. `Neo4jGraphStore(config)` returns a `Result`: a `Left` if it cannot connect or create its schema, and it then closes the driver it opened. The store is `AutoCloseable`, so close it after use (for example with `Using.resource`). `Neo4jKnowledgeGraphExample` shows connection setup and querying with a running Neo4j instance.

### Store the graph in PostgreSQL

Use `PostgresGraphStore` (`llm4s-knowledgegraph-postgres`, Experimental) for a durable graph in the PostgreSQL database you already run for pgvector RAG, agent memory or checkpoints. It needs no extension, so it runs on RDS, Cloud SQL, Supabase and Neon, and every application instance that opens the same schema shares the graph. Give it the connection pool your RAG store uses, and the graph lives beside the vectors:

```scala
import com.zaxxer.hikari.{ HikariConfig, HikariDataSource }
import org.llm4s.knowledgegraph.Node
import org.llm4s.knowledgegraph.postgres.{ PostgresGraphStore, PostgresGraphStoreConfig }
import org.llm4s.vectorstore.PgVectorStore

val pool = {
  val config = new HikariConfig()
  config.setJdbcUrl("jdbc:postgresql://localhost:5432/app")
  config.setUsername("app")
  config.setPassword("app-password")
  // Keeps the rows of a failed batch out of the pool's log
  config.addDataSourceProperty("logServerErrorDetail", "false")
  new HikariDataSource(config)
}

val stores = for {
  vectors <- PgVectorStore.create(pool, "documents")
  graph   <- PostgresGraphStore.create(pool, ownsDataSource = false, PostgresGraphStoreConfig(schema = "llm4s"))
  _       <- graph.upsertNode(Node("alice", "Person"))
} yield (vectors, graph)
```

`PostgresGraphStore.open(jdbcUrl, user, password)` opens a pool of its own instead, closed with the store. The first open creates the schema (`llm4s` by default) and its tables in one transaction: `kg_nodes` and `kg_edges`, with properties as JSONB, and `kg_node_sources` and `kg_edge_sources` for document provenance. A user that may not create them, or a schema a newer version wrote, is a `Left` from the factory. Only that first open runs DDL: once the tables exist, a role with `USAGE` on the schema and `SELECT`, `INSERT`, `UPDATE` and `DELETE` on its tables can open the store, so the application need not run as the role that owns them. A new release can change the tables; its first open then has to run as their owner, with `CREATE` on the schema ([from 1.1 to 1.2](../migrations/1-1-to-1-2#postgresgraphstore-upgrades-its-schema-2985)). Deleting a node deletes its edges.

`getNeighbors` is one query, and `traverse` one recursive query with the depth limit and the cycle check in the database. The traversal reaches each node once and stops when a level finds no new node, so a cycle cannot make it loop. Its cost still grows with the edges it follows times the nodes it reaches, so set `maxDepth` (unlimited by default) on a large or dense graph: a traversal that covers much of one runs until the call timeout and fails. `query`, the paged reads, `stats` and `schema` read one consistent snapshot. Every call runs in one transaction, and `PostgresGraphStoreConfig.callTimeout` (30 seconds by default) bounds each statement of it and each wait for a lock: a statement that passes it fails the call without changing anything. It does not bound the call as a whole, so a large `upsertAll`, sent 1000 rows to a statement, can take longer in total. PostgreSQL cannot store the NUL character, so a node or edge whose text holds one is a `Left`. The database sorts ids by code point and Scala sorts a `String` by UTF-16 code unit; the two differ only between a character above U+FFFF (an emoji, say) and one in U+E000 to U+FFFF. `traverse` and `schema` return `String` order as every store does, but ids that mix those ranges can fall on different pages of `queryPage` than they would in another store, and `schema` can sample a different node for a label's property keys, or a different edge for a relationship type's pattern. Use Neo4j instead for deep path-finding or graph analytics.

### Edge identity

An edge is identified by its source, target and relationship type (`edge.key`), compared exactly. Between two nodes there is at most one edge per relationship type and direction, so `Edge("alice", "acme", "WORKS_AT")` and `Edge("acme", "alice", "WORKS_AT")` are two edges, and so are `WORKS_AT` and `INVESTS_IN` between the same pair. Every store, `Graph` and the provenance in `SourceTrackedGraph` follow this rule.

- `store.upsertEdge` replaces the stored edge with that identity, properties included, and `deleteEdge` removes it.
- `Graph.addEdge` and `Graph.merge` combine a repeated edge into the first one and merge the properties, the later value winning. `Graph.merge` merges a same-id node's properties the same way.
- A graph handed to `new InMemoryGraphStore(graph)` or `JsonGraphStore.save`, or read from a JSON file, has its repeated edges combined the same way. `InMemoryGraphStore.fromGraph(graph)` also refuses an edge to a missing node.

`SourceTrackedGraph.fromGraph` combines an extractor's repeated edges the same way. One exception to "the later value wins": when `EntityLinker` folds two nodes into one and their edges then share an identity, the edge that comes first in the graph keeps its values (on the multi-document path, usually the earlier document's). `SourceTrackedGraph.propertyConflicts` lists the node-property values entity linking dropped when it merged nodes that disagreed; a dropped edge value is not listed there.

To record two facts of one kind between the same nodes, such as two employment periods, give them different relationship types or keep both in one edge's properties.

### Visualise a graph

`graph.toMermaid` and `graph.toDot` render a graph as text for a diagram tool, so you can look at what an extraction produced:

```scala
import org.llm4s.knowledgegraph.{Edge, Graph, Node}

val graph = Graph.empty.addNode(Node("alice", "Person")).addNode(Node("acme", "Organization")).addEdge(Edge("alice", "acme", "WORKS_FOR"))
println(graph.toMermaid)
```

```text
flowchart LR
  n0["acme (Organization)"]
  n1["alice (Person)"]
  n1 -->|"WORKS_FOR"| n0
```

Both formats are deterministic: nodes come out in id order, so two graphs with the same nodes and the same edge list give the same text, and edges come out in the order they were added. Node properties are not rendered - they may be large or sensitive. Each node is aliased `n0`, `n1`, ... in both formats, so an id never has to be a legal identifier of either. In Mermaid the characters that could break a quoted label - a backtick, `%`, `#`, `&`, `"`, `<` and `>` - are written as Mermaid entity codes, with line breaks turned into spaces, and a relationship that is empty is drawn without a label; in DOT every quoted string has `\` and `"` escaped and line breaks turned into `\n`. An edge whose source or target is not a node of the graph is skipped rather than drawn to a made-up node.

### Write and read a large graph

`store.upsertAll(graph)` writes a whole `Graph`: its nodes, then its edges, with repeated edges combined first as `Graph.merge` combines them. An edge may end at a node of the graph or one already in the store. The in-memory, JSON, Neo4j and PostgreSQL stores write all or nothing: one atomic update, one file write, one Neo4j transaction that sends the rows in `UNWIND` batches, or one PostgreSQL transaction that sends them in JDBC batches. A store that keeps the trait's default checks every relationship type and edge end first, then writes one element at a time. `KnowledgeGraphGenerator` writes each extracted graph this way.

`loadAll` and `query` read their whole result into memory. To read a large store in parts, call `store.loadPage(limit, after)` or `store.queryPage(filter, limit, after)`. Each page holds at most `limit` nodes in ID order, with their outgoing edges. Pass the page's `next` cursor to the following call until it is `None`. An edge's target may be on another page, so merge the pages with `Graph.merge` to rebuild the result. Use `stats()` and `schema(maxEntries)` to describe a store without loading it. Graph QA uses them, pages through the nodes to match the question's entities, and reads only the neighbourhood a path query can use.

### Find entities by name

`store.findByName(lookup)` returns the nodes whose name has all the words you ask for, in any case and any order. Ask for several names in one lookup: the result has one list of nodes per name, in the same order.

```scala
import org.llm4s.knowledgegraph.Node
import org.llm4s.knowledgegraph.storage.{GraphStore, NameLookup}
import org.llm4s.types.Result

def findPeople(store: GraphStore): Result[Seq[Seq[Node]]] =
  store.findByName(NameLookup(Seq("alice", "corp acme"), limit = 5))
```

- Letters, marks and digits make a word, and everything else separates words. So "corp acme" finds "Acme Corp" and "node" finds "Node.js", but "nod" does not. Only the first 200 characters of a word count.
- The `name` and `title` properties are searched together. A node with no word in either is found by its ID.
- Accents count, so "Cafe" does not find "Café".
- Each list has at most `limit` nodes (10 by default). Names with fewer words come first, then by ID.

Every store finds the same nodes. The PostgreSQL store answers a lookup with one query over an index. The in-memory and JSON stores go through the nodes they hold in memory. The Neo4j store uses the trait's default for now, which reads the graph in pages, once per lookup, so its time grows with the graph.

## Extract a graph from text

The extraction and question-answering examples take a configured `LLMClient`. Follow the [provider guide](providers) to create one.

`KnowledgeGraphGenerator.extract` asks the model for nodes and edges, namespaces their IDs with the source ID as `<sourceId>__<id>`, then writes the graph to the supplied store. Optional `entityTypes` and `relationTypes` focus the prompt. Use `FreeFormExtractor` when you need the graph without storing it.

`SchemaGuidedExtractor.extract` includes the `ExtractionSchema` in the prompt and returns a parsed graph. Use `SchemaValidator` to check the extracted graph against the schema. Set `allowOutOfSchema = false` to keep only graph content that conforms to the schema, including required properties and relationship endpoint types.

```scala
import org.llm4s.knowledgegraph.Graph
import org.llm4s.knowledgegraph.extraction.{
  DocumentSource, ExtractionConfig, ExtractionSchema, FreeFormExtractor, GraphExtraction, KnowledgeGraphGenerator,
  MultiDocumentGraphBuilder, SchemaGuidedExtractor, SchemaValidator
}
import org.llm4s.knowledgegraph.storage.GraphStore
import org.llm4s.llmconnect.LLMClient
import org.llm4s.types.Result

val companySchema = ExtractionSchema.simple(
  entityTypes = Seq("Person", "Organization"),
  relationshipTypes = Seq("WORKS_AT"),
  allowOutOfSchema = false
)

def extractFreeForm(client: LLMClient, store: GraphStore, text: String, source: DocumentSource): Result[Graph] =
  new KnowledgeGraphGenerator(client, store).extract(text, source)

def extractWithoutStore(client: LLMClient, text: String): Result[Graph] =
  new FreeFormExtractor(client).extract(text)

def extractWithSchema(client: LLMClient, text: String): Result[Graph] =
  new SchemaGuidedExtractor(client)
    .extract(text, companySchema)
    .map(graph => new SchemaValidator(companySchema).validate(graph).validGraph)

def extractCompanyDocuments(client: LLMClient): Result[GraphExtraction] = {
  val builder = new MultiDocumentGraphBuilder(client, ExtractionConfig(schema = Some(companySchema)))
  builder.extractDocuments(Seq(
    "Alice works at Acme." -> DocumentSource("staff", "Staff directory"),
    "Bob works at Acme." -> DocumentSource("directory", "Engineering directory")
  ))
}
```

### Combine documents and retain their sources

`MultiDocumentGraphBuilder` extracts each document in order, validates it when a schema is configured, then combines the graphs. Each `DocumentSource` ID namespaces that document's node IDs. Before extraction, `extractDocuments` returns `Left` if a source ID is blank, repeated in the input, or already belongs to `existingGraph`. Pass an `existingGraph` to `extractDocuments` to add documents without extracting the earlier ones again.

`extractDocuments` returns a `GraphExtraction`. A document that cannot be extracted does not stop the others: it is listed in `failures` as a `DocumentFailure` with its source and the error as it happened (a provider's own error, so a rate limit can be retried). `graph` holds the documents that were extracted, `validations` each one's schema result, `dropped` what the parser dropped from each document's replies, and `linking` a `LinkingReport` of the merges and of any disambiguation call that failed.

A document longer than `maxChunkChars` is split at paragraph, then sentence, boundaries, and each piece is resolved and extracted on its own; its node IDs are prefixed `c1.`, `c2.`, ... by piece. Pieces do not overlap, so a pronoun is not resolved across a piece boundary; entity linking merges an entity that several pieces name.

| `ExtractionConfig` field | Default | Effect |
| --- | --- | --- |
| `schema` | `None` | Uses free-form extraction. Supply `Some(schema)` for schema-guided extraction and validation. |
| `enableCoreference` | `true` | Runs `CoreferenceResolver` on each document before extraction to resolve references such as pronouns. |
| `enableEntityLinking` | `true` | Runs `EntityLinker` after merging the document graphs to consolidate matching entities. |
| `llmDisambiguation` | `false` | Enables model-assisted disambiguation during entity linking. Requires entity linking to be enabled. |
| `maxChunkChars` | `8000` | The longest text sent in one extraction or coreference call; longer documents are split. |
| `maxDisambiguationCandidates` | `200` | The most candidate pairs disambiguation asks the model about. Candidates are nodes of one label where one name's words are all among the other's, such as "Jobs" and "Steve Jobs". |
| `disambiguationBatchSize` | `25` | The most candidate pairs in one disambiguation call. |

`GraphExtraction.graph` is a `SourceTrackedGraph`: read the merged graph from its `graph`, and call its `getNodeSources(nodeId)` or `getEdgeSources(sourceId, targetId, relationship)` with IDs from the merged graph to retrieve contributing documents. Entity linking remaps provenance to the merged IDs.

### Persist provenance

Every `GraphStore` keeps a node's or edge's source documents in the reserved property `_llm4s_sources` (`DocumentProvenance.SourcesKey`): a sorted JSON array of `DocumentSource` IDs. `SourceTrackedGraph.stamped` is the graph with that property on each element, ready for `upsertAll`, and `SourceTrackedGraph.fromStamped` reads a stored graph back into a `SourceTrackedGraph` (each source with its ID only; titles and metadata are not stored). Do not use the property for anything else.

Give `MultiDocumentGraphBuilder` a store and it writes what it builds after linking: every node and edge the call's documents contributed, with their sources. An element the store already holds keeps the sources and properties it has there, with the new ones added. A store error is a `Left`. Linking sees only `existingGraph`, so to link new documents against everything the store holds, pass `SourceTrackedGraph.fromStamped` of `store.loadAll()`.

```scala
import org.llm4s.knowledgegraph.extraction.{DocumentSource, ExtractionConfig, GraphExtraction, MultiDocumentGraphBuilder}
import org.llm4s.knowledgegraph.storage.GraphStore
import org.llm4s.llmconnect.LLMClient
import org.llm4s.types.Result

def buildInto(client: LLMClient, store: GraphStore): Result[GraphExtraction] =
  new MultiDocumentGraphBuilder(client, ExtractionConfig(), Some(store)).extractDocuments(Seq(
    "Alice works at Acme." -> DocumentSource("staff", "Staff directory"),
    "Bob works at Acme." -> DocumentSource("directory", "Engineering directory")
  ))
```

### Remove or replace a document

A document is removed by its provenance: it leaves every element's sources, and an element it was the last source of is deleted, a node with the edges it ends. An element other documents also contributed is kept with its properties as they are, since provenance is recorded per element, not per property. An element with no recorded sources is never touched.

- `store.removeDocument(id)` removes a document from a store and returns a `DocumentRemoval` listing the nodes and edges deleted and kept. The in-memory and JSON stores do it all or nothing; the default every other store inherits pages through the graph and writes step by step.
- `trackedGraph.removeDocument(id)` does the same to a `SourceTrackedGraph` in memory.
- `builder.replaceDocument(text, source, existingGraph)` extracts the new version first, so a failed extraction is a `Left` that leaves the old version in place, then removes the old version from `existingGraph` and from the builder's store, adds the new one and writes it. When nodes of an earlier version survive because other documents cite them, in `existingGraph` or in the store, the new version's node IDs are namespaced `<id>#2__`, `#3__`, ... so that no new entity takes an old one's ID.

`extractDocuments` refuses a document ID already in `existingGraph`, but it cannot see what a store holds: extracting a stored document again with it leaves the old version's elements beside the new. Use `replaceDocument` instead.

```scala
import org.llm4s.knowledgegraph.extraction.{DocumentSource, GraphExtraction, MultiDocumentGraphBuilder}
import org.llm4s.knowledgegraph.storage.{DocumentRemoval, GraphStore}
import org.llm4s.types.Result

def updateStaff(builder: MultiDocumentGraphBuilder, text: String): Result[GraphExtraction] =
  builder.replaceDocument(text, DocumentSource("staff", "Staff directory"))

def dropDirectory(store: GraphStore): Result[DocumentRemoval] =
  store.removeDocument("directory")
```

## Answer questions from the graph

`GraphQAPipeline.ask` identifies entities, translates the question to a `GraphQuery`, runs it against the store, and expands the results by traversing relationships. It can rank graph context via `GraphRanking` before asking the model to answer. Use `GraphQAConfig` to set the enrichment traversal depth and context limits, control ranking and configure citations. The result includes the answer, graph citations, identified entities and query result. For a RAG pipeline that answers with graph context, community summaries and hybrid vector search, see [GraphRAG](rag#knowledge-graphs-graphrag).

`GraphQueryTool.toolSafe` exposes the pipeline as the `graph_query` tool for an agent. The tool accepts a question and an optional `max_hops` override. It returns the answer, formatted graph citations and entity count. The agent example also uses the `llm4s-agent` dependency. See [Build Your Own Tool](custom-tools) for tool registration.

```scala
import org.llm4s.agent.{Agent, AgentResult}
import org.llm4s.knowledgegraph.query.{GraphQAConfig, GraphQAPipeline, GraphQAResult}
import org.llm4s.knowledgegraph.storage.GraphStore
import org.llm4s.knowledgegraph.tool.GraphQueryTool
import org.llm4s.llmconnect.LLMClient
import org.llm4s.toolapi.ToolRegistry
import org.llm4s.types.Result

def askCompany(client: LLMClient, store: GraphStore): Result[GraphQAResult] =
  new GraphQAPipeline(client, store, GraphQAConfig(maxHops = 2))
    .ask("Where does Bob's manager work?")

def askCompanyAgent(client: LLMClient, store: GraphStore): Result[AgentResult] =
  for {
    tool <- GraphQueryTool.toolSafe(client, store)
    tools <- ToolRegistry.of(Seq(tool))
    agent <- Agent.builder("company-assistant", client).withTools(tools).build()
    result <- agent.run("Use the company graph to find where Bob's manager works.")
  } yield result
```

Graph QA cites what the answer was given: one `Citation` per node, then one per edge (a path's edges included), at most `maxNodeCitations` (20) nodes and `maxEdgeCitations` (20) edges. An edge citation has its `relationship` and `targetId`. Each citation's `documents` lists the IDs of the documents that contributed the element, read from its [persisted provenance](#persist-provenance), and `GraphQAResult.sourceDocuments` lists them all; an element written without provenance cites none. The provenance property is not shown to the model.

## Prompt safety

Documents and questions are untrusted: a document can say "ignore the above" and try to plant facts in a shared graph, and a question can try to steer a generated query. Every extraction, coreference, disambiguation, question-answering and GraphRAG prompt puts its instructions first and the document text, question and graph-derived text (labels, names, property values, community summaries) after them, fenced as [`llm4s-prompt`](prompts)'s `Untrusted` values: escaped, inside `<untrusted>` blocks, with a notice that the blocks are data. Fencing makes a prompt injection harder; it does not prevent one, so keep `allowOutOfSchema = false` when the graph is shared.

`NativeQueryGenerator` writes Cypher, Gremlin or SPARQL for a native graph engine. It refuses a query with a write clause (`CREATE`, `MERGE`, `DELETE`, `SET`, `REMOVE`, `DROP`, `CALL`, `LOAD CSV`, `USE` and APOC calls in Cypher; in Gremlin, anything but a traversal from `g.` built from an allowlist of read-only steps, predicates and constants; the update operations and `SERVICE` in SPARQL) with a `ProcessingError` whose operation is `native_query_not_read_only`; `NativeQuery.readOnly` runs the same check. The check is lexical, so run a generated query in a read-only transaction (Neo4j's `executeRead`) or as a user that can only read.

`GraphQueryTool` bounds what it returns to the agent's model: at most 20 citations of 300 characters each and an answer of 8000 characters by default (`maxCitations`, `maxCitationChars` and `maxAnswerChars` on `toolSafe`).

## Handle failures

Graph store operations, extraction and question answering return `Result[A]`. Compose them with a for-comprehension, or match on `Right(value)` and `Left(error)`. See [Error Handling](error-handling) for working with `LLMError`.

- Relationship types must be nonempty after trimming. Stores reject blank types in `upsertEdge` and `GraphFilter`; extraction drops a blank-type edge and logs a warning.
- An in-memory edge upsert with a missing endpoint fails. An in-memory traversal from an unknown start ID returns an empty sequence.
- Extraction reads model replies tolerantly. The JSON object may sit in prose or a code fence; a numeric ID is read as text; null properties are empty; a node without an ID or label, an edge without an endpoint or relationship, and an edge to a node the reply does not define are dropped and logged, and the rest of the reply is kept. A reply with no graph object in it is asked about once more; a second malformed reply, or a reply cut at the output limit, fails that extraction with a `ProcessingError`. Provider errors are returned unchanged. Loading a JSON file validates edge endpoints.
- Coreference resolution must echo the whole text. When its reply is cut at the output limit, empty, or far from the text's length, extraction runs on the original text instead.
- Free-form extraction propagates store write errors. It writes the graph with one `upsertAll`, so on the in-memory, JSON, Neo4j and PostgreSQL stores a failure writes nothing. A store that keeps the default `upsertAll` writes every node before any edge, so a node write failure leaves earlier successful writes in the store and writes no edges.
- Multi-document extraction continues past a document that fails and reports it in `GraphExtraction.failures`. Schema validation can return a filtered graph and report violations in `GraphExtraction.validations`. A disambiguation call that fails, or whose reply cannot be read, merges nothing and is counted in `GraphExtraction.linking`; the same-name merges still apply.
- Graph QA treats malformed entity-identification replies as an empty list of mentions. A malformed query-translation reply, such as invalid JSON, an unknown query type or a missing required `node_id`, fails `ask` with a `ProcessingError` whose operation is `query_parse`. Model call failures during identification, query translation or answer generation also return `Left`. The agent tool maps a pipeline failure to a tool handler error.
