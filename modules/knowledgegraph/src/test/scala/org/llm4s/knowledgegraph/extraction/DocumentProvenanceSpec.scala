package org.llm4s.knowledgegraph.extraction

import org.llm4s.knowledgegraph.{ DocumentProvenance, Edge, Graph, Node }
import org.llm4s.knowledgegraph.query.ScriptedLLM
import org.llm4s.knowledgegraph.storage.{ GraphStore, InMemoryGraphStore }
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

/** Persisted document provenance, and removing or replacing a document (#2979). */
class DocumentProvenanceSpec extends AnyFunSuite with Matchers {

  private def ok[A](r: org.llm4s.types.Result[A]): A = r.fold(e => fail(e.message), identity)

  private def reply(nodes: (String, String, String)*)(edges: (String, String, String)*): String =
    ujson.write(
      ujson.Obj(
        "nodes" -> ujson.Arr.from(nodes.map { case (id, label, name) =>
          ujson.Obj("id" -> id, "label" -> label, "properties" -> ujson.Obj("name" -> name))
        }),
        "edges" -> ujson.Arr.from(edges.map { case (s, t, r) =>
          ujson.Obj("source" -> s, "target" -> t, "relationship" -> r)
        })
      )
    )

  private val aliceAtAcme =
    reply(("alice", "Person", "Alice"), ("acme", "Organization", "Acme"))(("alice", "acme", "WORKS_FOR"))
  private val bobAtAcme =
    reply(("bob", "Person", "Bob"), ("acme", "Organization", "Acme"))(("bob", "acme", "WORKS_FOR"))
  private val aliceAtGlobex =
    reply(("alice", "Person", "Alice"), ("globex", "Organization", "Globex"))(("alice", "globex", "WORKS_FOR"))

  private val config = ExtractionConfig(enableCoreference = false)

  private def names(g: Graph): Set[String] = g.nodes.values.map(_.properties("name").str).toSet

  private def idOf(g: Graph, name: String): String =
    g.nodes.values.find(_.properties("name").str == name).map(_.id).getOrElse(fail(s"no $name"))

  /** doc1 says Alice works at Acme, doc2 that Bob does; linking makes Acme one node, `doc1__acme`. */
  private def built(store: Option[GraphStore]): GraphExtraction =
    ok(
      new MultiDocumentGraphBuilder(new ScriptedLLM(aliceAtAcme, bobAtAcme), config, store)
        .extractDocuments(Seq("Alice works at Acme." -> DocumentSource("doc1"), "Bob too." -> DocumentSource("doc2")))
    )

  /** The store's graph as a tracked graph, to compare with the builder's. */
  private def storedTracked(store: GraphStore): SourceTrackedGraph = SourceTrackedGraph.fromStamped(ok(store.loadAll()))

  // --- The representation ---

  test("DocumentProvenance reads and writes a sorted array of document ids, and an empty set removes it") {
    val n = DocumentProvenance.withSources(Node("a", "X", Map("k" -> ujson.Str("v"))), Set("d2", "d1"))
    n.properties(DocumentProvenance.SourcesKey) shouldBe ujson.Arr(ujson.Str("d1"), ujson.Str("d2"))
    DocumentProvenance.sources(n) shouldBe Set("d1", "d2")
    DocumentProvenance.facts(n.properties) shouldBe Map("k" -> ujson.Str("v"))
    DocumentProvenance.withSources(n, Set.empty).properties.keySet shouldBe Set("k")
    DocumentProvenance.sources(Node("b", "X", Map(DocumentProvenance.SourcesKey -> ujson.Str("d1")))) shouldBe empty
    DocumentProvenance.sources(Edge("a", "b", "R")) shouldBe empty
  }

  test("stamped and fromStamped round-trip a tracked graph's provenance; untracked elements stay untracked") {
    val tracked = built(None).graph
    val plain   = Node("note", "Note")
    val g       = tracked.stamped.addNode(plain)
    val back    = SourceTrackedGraph.fromStamped(g)
    back.nodeSources shouldBe tracked.nodeSources
    back.edgeSources shouldBe tracked.edgeSources
    back.graph.nodes - "note" shouldBe tracked.graph.nodes
    back.graph.nodes("note") shouldBe plain
    back.sources.map(_.id) shouldBe Seq("doc1", "doc2")
  }

  // --- Removing a document in memory ---

  test("SourceTrackedGraph.removeDocument deletes what only the document contributed and keeps shared elements") {
    val tracked = built(None).graph
    val acme    = idOf(tracked.graph, "Acme")
    val removed = tracked.removeDocument("doc1")
    names(removed.graph) shouldBe Set("Acme", "Bob")
    removed.nodeSources(acme) shouldBe Set("doc2")
    removed.graph.edges.map(_.relationship) shouldBe List("WORKS_FOR")
    removed.edgeSources.values.toSet shouldBe Set(Set("doc2"))
    removed.sources.map(_.id) shouldBe Seq("doc2")
    removed.removeDocument("doc2").graph shouldBe Graph.empty
    tracked.removeDocument("absent") shouldBe tracked
  }

  test("SourceTrackedGraph.removeDocument keeps a node with no recorded sources, and drops edges to deleted nodes") {
    val tracked = SourceTrackedGraph
      .fromGraph(
        Graph.empty.addNode(Node("a", "X")).addNode(Node("b", "X")).addEdge(Edge("a", "b", "R")),
        DocumentSource("d")
      )
    val withNote = tracked.copy(graph = tracked.graph.addNode(Node("n", "Note")).addEdge(Edge("n", "a", "ABOUT")))
    val removed  = withNote.removeDocument("d")
    removed.graph.nodes.keySet shouldBe Set("n")
    removed.graph.edges shouldBe empty
  }

  // --- The builder's store ---

  test("with a store, extractDocuments writes every element with its sources") {
    val store      = new InMemoryGraphStore()
    val extraction = built(Some(store))
    val stored     = storedTracked(store)
    stored.graph.nodes shouldBe extraction.graph.graph.nodes
    stored.graph.edges.toSet shouldBe extraction.graph.graph.edges.toSet
    stored.nodeSources shouldBe extraction.graph.nodeSources
    stored.edgeSources shouldBe extraction.graph.edgeSources
    stored.nodeSources(idOf(stored.graph, "Acme")) shouldBe Set("doc1", "doc2")
  }

  test("without a store, nothing is written anywhere and the result is the same") {
    val store = new InMemoryGraphStore()
    built(None).graph shouldBe built(Some(store)).graph
  }

  test("replaceDocument with the graph in memory and a store: the old version goes, shared elements stay") {
    val store   = new InMemoryGraphStore()
    val first   = built(Some(store))
    val acme    = idOf(first.graph.graph, "Acme")
    val builder = new MultiDocumentGraphBuilder(new ScriptedLLM(aliceAtGlobex), config, Some(store))
    val replaced =
      ok(builder.replaceDocument("Alice moved to Globex.", DocumentSource("doc1"), Some(first.graph))).graph

    names(replaced.graph) shouldBe Set("Alice", "Acme", "Bob", "Globex")
    replaced.nodeSources(acme) shouldBe Set("doc2")
    replaced.nodeSources(idOf(replaced.graph, "Globex")) shouldBe Set("doc1")
    val edges = replaced.graph.edges.map(e => (e.source, e.target)).toSet
    (edges should not).contain((idOf(first.graph.graph, "Alice"), acme))
    edges should contain((idOf(replaced.graph, "Alice"), idOf(replaced.graph, "Globex")))
    // A node of the old version survives as doc1__acme, so the new version is namespaced afresh
    acme shouldBe "doc1__acme"
    idOf(replaced.graph, "Globex") shouldBe "doc1#2__globex"

    val stored = storedTracked(store)
    stored.graph.nodes shouldBe replaced.graph.nodes
    stored.graph.edges.toSet shouldBe replaced.graph.edges.toSet
    stored.nodeSources shouldBe replaced.nodeSources
    stored.edgeSources shouldBe replaced.edgeSources
  }

  test("replaceDocument with only a store removes the old version from it and writes the new one") {
    val store = new InMemoryGraphStore()
    built(Some(store))
    val builder  = new MultiDocumentGraphBuilder(new ScriptedLLM(aliceAtGlobex), config, Some(store))
    val replaced = ok(builder.replaceDocument("Alice moved to Globex.", DocumentSource("doc1")))
    replaced.graph.graph.nodes.keySet shouldBe Set("doc1#2__alice", "doc1#2__globex")

    val stored = storedTracked(store)
    stored.graph.nodes.keySet shouldBe Set("doc1__acme", "doc2__bob", "doc1#2__alice", "doc1#2__globex")
    stored.nodeSources("doc1__acme") shouldBe Set("doc2")
    stored.nodeSources("doc1#2__alice") shouldBe Set("doc1")
    stored.edgeSources.keySet shouldBe Set(
      ("doc2__bob", "doc1__acme", "WORKS_FOR"),
      ("doc1#2__alice", "doc1#2__globex", "WORKS_FOR")
    )
  }

  /** A later version of doc1 that names an entity `acme` again, as its first version did. */
  private val aliceAtAcmeHoldings =
    reply(("alice", "Person", "Alice"), ("acme", "Organization", "Acme Holdings"))(("alice", "acme", "WORKS_FOR"))

  test("a third version, with only a store, never takes the id of a node its first version left to another document") {
    val store = new InMemoryGraphStore()
    built(Some(store))
    val doc1 = DocumentSource("doc1")
    ok(new MultiDocumentGraphBuilder(new ScriptedLLM(aliceAtGlobex), config, Some(store)).replaceDocument("v2", doc1))
    val shared = ok(store.getNode("doc1__acme")).get
    DocumentProvenance.sources(shared) shouldBe Set("doc2")

    // Removing v2 keeps nothing, so only the store knows that doc1__acme is still there
    val third =
      ok(
        new MultiDocumentGraphBuilder(new ScriptedLLM(aliceAtAcmeHoldings), config, Some(store))
          .replaceDocument("v3", doc1)
      )

    ok(store.getNode("doc1__acme")) shouldBe Some(shared)
    val own = idOf(third.graph.graph, "Acme Holdings")
    own should not be "doc1__acme"
    DocumentProvenance.sources(ok(store.getNode(own)).get) shouldBe Set("doc1")
    val stored = storedTracked(store)
    names(stored.graph) shouldBe Set("Acme", "Bob", "Alice", "Acme Holdings")
    stored.edgeSources(("doc2__bob", "doc1__acme", "WORKS_FOR")) shouldBe Set("doc2")
    stored.edgeSources((idOf(stored.graph, "Alice"), own, "WORKS_FOR")) shouldBe Set("doc1")
  }

  test("extracting a document again after the store removed it never takes the id of a node the removal kept") {
    val store = new InMemoryGraphStore()
    built(Some(store))
    ok(store.removeDocument("doc1")).keptNodeIds shouldBe Seq("doc1__acme")
    val shared = ok(store.getNode("doc1__acme")).get
    DocumentProvenance.sources(shared) shouldBe Set("doc2")

    val again = ok(
      new MultiDocumentGraphBuilder(new ScriptedLLM(aliceAtAcmeHoldings), config, Some(store))
        .extractDocuments(Seq("Alice works at Acme Holdings." -> DocumentSource("doc1")))
    )

    ok(store.getNode("doc1__acme")) shouldBe Some(shared)
    val own = idOf(again.graph.graph, "Acme Holdings")
    own should not be "doc1__acme"
    DocumentProvenance.sources(ok(store.getNode(own)).get) shouldBe Set("doc1")
    names(storedTracked(store).graph) shouldBe Set("Acme", "Bob", "Alice", "Acme Holdings")
  }

  test("replaceDocument of a document nothing holds adds it") {
    val store    = new InMemoryGraphStore()
    val builder  = new MultiDocumentGraphBuilder(new ScriptedLLM(aliceAtAcme), config, Some(store))
    val replaced = ok(builder.replaceDocument("Alice works at Acme.", DocumentSource("doc1"))).graph
    replaced.graph.nodes.keySet shouldBe Set("doc1__alice", "doc1__acme")
    storedTracked(store).nodeSources shouldBe replaced.nodeSources
  }

  test("a failed extraction is a Left and leaves the old version in memory and in the store") {
    val store  = new InMemoryGraphStore()
    val first  = built(Some(store))
    val before = ok(store.loadAll())
    // Two replies with no graph in them: the extraction fails after its one retry
    val builder = new MultiDocumentGraphBuilder(new ScriptedLLM("no graph", "still none"), config, Some(store))
    builder.replaceDocument("?", DocumentSource("doc1"), Some(first.graph)) shouldBe a[Left[_, _]]
    ok(store.loadAll()).nodes shouldBe before.nodes
    builder.replaceDocument(" ", DocumentSource(" ")) shouldBe a[Left[_, _]]
  }

  test("a write keeps the sources and properties the store already has for an element") {
    val acme  = Node("acme", "Organization", Map("name" -> ujson.Str("Acme"), "founded" -> ujson.Num(1950)))
    val store = new InMemoryGraphStore()
    ok(store.upsertNode(DocumentProvenance.withSources(acme, Set("old"))))
    val existing = storedTracked(store)
    // The store has learnt of another document since the graph was read
    ok(store.upsertNode(DocumentProvenance.withSources(acme, Set("old", "other"))))

    ok(
      new MultiDocumentGraphBuilder(new ScriptedLLM(aliceAtAcme), config, Some(store))
        .extractDocuments(Seq("Alice works at Acme." -> DocumentSource("doc1")), Some(existing))
    )
    val stored = ok(store.getNode("acme")).get
    DocumentProvenance.sources(stored) shouldBe Set("old", "other", "doc1")
    stored.properties("founded") shouldBe ujson.Num(1950)
    DocumentProvenance.sources(ok(store.getNode("doc1__alice")).get) shouldBe Set("doc1")
  }

  test("a document that fails is not written, and the others are") {
    val store = new InMemoryGraphStore()
    val extraction = ok(
      new MultiDocumentGraphBuilder(new ScriptedLLM(aliceAtAcme, "no graph", "still none"), config, Some(store))
        .extractDocuments(Seq("a" -> DocumentSource("doc1"), "b" -> DocumentSource("doc2")))
    )
    extraction.failures.map(_.source.id) shouldBe Seq("doc2")
    storedTracked(store).sources.map(_.id) shouldBe Seq("doc1")
  }

  test("namespaceFor picks the source id, or the first <id>#n no node lies under") {
    MultiDocumentGraphBuilder.namespaceFor("d", Set("x__a", "dd__a")) shouldBe "d"
    MultiDocumentGraphBuilder.namespaceFor("d", Set("d__a")) shouldBe "d#2"
    MultiDocumentGraphBuilder.namespaceFor("d", Set("d__a", "d#2__b")) shouldBe "d#3"
  }
}
