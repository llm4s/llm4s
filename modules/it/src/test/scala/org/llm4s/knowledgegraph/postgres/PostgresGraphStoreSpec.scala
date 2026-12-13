package org.llm4s.knowledgegraph.postgres

import org.llm4s.agent.graph.postgres.PgCheckpointerDb
import org.llm4s.it.tags.Docker
import org.llm4s.knowledgegraph.{ Edge, Graph, Node }
import org.llm4s.knowledgegraph.extraction.{ DocumentSource, KnowledgeGraphGenerator }
import org.llm4s.knowledgegraph.query.{ GraphQAConfig, GraphQAPipeline }
import org.llm4s.knowledgegraph.storage.{ Direction, InMemoryGraphStore, TraversalConfig }
import org.llm4s.security.Secret
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration._
import scala.util.Using

/**
 * What [[PostgresGraphStore]] promises beyond the shared contract (#2985), against a live PostgreSQL: the versioned
 * schema, opening it without DDL rights, durability across stores, schema isolation, all-or-nothing batches, the call
 * timeout, cascades into the provenance tables, `String` order where the database's differs, and the knowledge-graph
 * pipelines running on it unchanged. Tier 2 (`@Docker`): see
 * `PgCheckpointerDb`; the tests cancel unless `POSTGRES_TEST_ENABLED=true`.
 */
@Docker
class PostgresGraphStoreSpec extends AnyFunSuite with Matchers with BeforeAndAfterAll {

  private val schemas = new java.util.concurrent.ConcurrentLinkedQueue[String]()
  private val roles   = new java.util.concurrent.ConcurrentLinkedQueue[String]()

  override def afterAll(): Unit = {
    schemas.forEach(s => PgCheckpointerDb.dropSchema(s))
    // a role is not in any schema: its grants went with the schemas above, and it is dropped by name
    roles.forEach { r =>
      scala.util.Try(PgCheckpointerDb.execute(s"DROP OWNED BY $r")): Unit
      scala.util.Try(PgCheckpointerDb.execute(s"DROP ROLE IF EXISTS $r")): Unit
    }
  }

  private def ok[A](r: org.llm4s.types.Result[A]): A = r.fold(e => fail(s"expected Right, got Left($e)"), identity)

  private def freshConfig(): PostgresGraphStoreConfig = {
    PgCheckpointerDb.require()
    val schema = PgCheckpointerDb.freshSchema()
    schemas.add(schema)
    PostgresGraphStoreConfig(schema = schema, callTimeout = 10.seconds)
  }

  private def open(config: PostgresGraphStoreConfig): PostgresGraphStore =
    ok(
      PostgresGraphStore.open(
        PgCheckpointerDb.jdbcUrl,
        PgCheckpointerDb.user,
        Secret(PgCheckpointerDb.password),
        config
      )
    )

  private def withStore(body: (PostgresGraphStore, PostgresGraphStoreConfig) => Unit): Unit = {
    val config = freshConfig()
    Using.resource(open(config))(store => body(store, config))
  }

  private def count(sql: String): Long = PgCheckpointerDb.scalar(sql)(_.getLong(1))

  test("a fresh schema is created at version 1 with the graph and provenance tables, and reopening keeps the data") {
    val config = freshConfig()
    Using.resource(open(config))(store => ok(store.upsertNode(Node("a", "P", Map("k" -> ujson.Str("v"))))))
    count(s"SELECT version FROM ${config.schema}.kg_schema_version") shouldBe 1L
    Seq("kg_nodes", "kg_edges", "kg_node_sources", "kg_edge_sources").foreach { table =>
      count(
        s"SELECT count(*) FROM information_schema.tables WHERE table_schema = '${config.schema}' AND table_name = '$table'"
      ) shouldBe 1L
    }
    Using.resource(open(config))(store =>
      ok(store.getNode("a")) shouldBe Some(Node("a", "P", Map("k" -> ujson.Str("v"))))
    )
  }

  test("a schema a newer build wrote is refused by the factory") {
    val config = freshConfig()
    open(config).close()
    PgCheckpointerDb.execute(s"UPDATE ${config.schema}.kg_schema_version SET version = 99")
    val refused =
      PostgresGraphStore.open(
        PgCheckpointerDb.jdbcUrl,
        PgCheckpointerDb.user,
        Secret(PgCheckpointerDb.password),
        config
      )
    refused.left.map(_.message).swap.toOption.get should include("version 99")
  }

  test("a role with only DML rights opens a schema that is already current, and cannot create one") {
    val config = freshConfig()
    open(config).close()
    val role     = s"llm4s_it_dml_${java.util.UUID.randomUUID().toString.replace("-", "").take(16)}"
    val password = "dml-only"
    roles.add(role)
    PgCheckpointerDb.execute(s"CREATE ROLE $role LOGIN PASSWORD '$password'")
    PgCheckpointerDb.execute(s"GRANT USAGE ON SCHEMA ${config.schema} TO $role")
    PgCheckpointerDb.execute(
      s"GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA ${config.schema} TO $role"
    )
    def openAs(c: PostgresGraphStoreConfig) =
      PostgresGraphStore.open(PgCheckpointerDb.jdbcUrl, role, Secret(password), c)

    Using.resource(ok(openAs(config))) { store =>
      ok(store.upsertAll(Graph(Map("a" -> Node("a", "P"), "b" -> Node("b", "P")), List(Edge("a", "b", "R")))))
      ok(store.traverse("a")).map(_.id) shouldBe Seq("a", "b")
      ok(store.deleteNode("a"))
      ok(store.stats()).nodeCount shouldBe 1L
    }
    // the role really has no DDL rights: a schema that does not exist yet is refused, not created
    val refused = openAs(freshConfig())
    refused.left.map(_.message).swap.toOption.get should include("permission denied")
  }

  test("several stores opening one new schema at once all succeed") {
    val config = freshConfig()
    val opened = (1 to 4).map(_ => scala.concurrent.Future(open(config))(scala.concurrent.ExecutionContext.global))
    val stores = opened.map(f => scala.concurrent.Await.result(f, 60.seconds))
    stores.foreach(_.close())
    count(s"SELECT count(*) FROM ${config.schema}.kg_schema_version") shouldBe 1L
  }

  test("two schemas in one database are two graphs") {
    withStore { (first, _) =>
      withStore { (second, _) =>
        ok(first.upsertNode(Node("a", "P")))
        ok(second.getNode("a")) shouldBe None
        ok(second.stats()).nodeCount shouldBe 0L
      }
    }
  }

  test("a caller's pool can be shared, and is left open when the store closes") {
    val config = freshConfig()
    Using.resource(PgCheckpointerDb.pool()) { pool =>
      ok(PostgresGraphStore.create(pool, ownsDataSource = false, config)).close()
      pool.isClosed shouldBe false
      Using.resource(ok(PostgresGraphStore.create(pool, ownsDataSource = false, config)))(s => ok(s.stats()))
    }
  }

  test("every ujson value round-trips through JSONB") {
    withStore { (store, _) =>
      val props = Map(
        "s"       -> ujson.Str("héllo 名前 \"quoted\""),
        "n"       -> ujson.Num(-12.5),
        "big"     -> ujson.Num(9.007199254740991e15),
        "b"       -> ujson.Bool(false),
        "null"    -> ujson.Null,
        "arr"     -> ujson.Arr(1, "two", ujson.Arr(), ujson.Obj()),
        "obj"     -> ujson.Obj("z" -> 1, "a" -> ujson.Obj("deep" -> ujson.Arr(true))),
        "spaced " -> ujson.Str("")
      )
      ok(store.upsertNode(Node("n", "Label with spaces", props)))
      ok(store.getNode("n")) shouldBe Some(Node("n", "Label with spaces", props))
    }
  }

  test("upsertAll writes nothing when any element cannot be stored") {
    withStore { (store, _) =>
      val nodes = (1 to 500).map(i => Node(f"n$i%04d", "P")) :+ Node("zz", "P", Map("bad" -> ujson.Str("nul\u0000")))
      val graph = Graph(nodes.map(n => n.id -> n).toMap, List(Edge("n0001", "n0002", "R")))
      store.upsertAll(graph) shouldBe a[Left[_, _]]
      ok(store.stats()).nodeCount shouldBe 0L
    }
  }

  test("deleting a node removes its edges and their provenance rows") {
    withStore { (store, config) =>
      ok(store.upsertAll(Graph(Map("a" -> Node("a", "P"), "b" -> Node("b", "P")), List(Edge("a", "b", "R")))))
      PgCheckpointerDb.execute(s"INSERT INTO ${config.schema}.kg_node_sources VALUES ('a', 'doc-1')")
      PgCheckpointerDb.execute(s"INSERT INTO ${config.schema}.kg_edge_sources VALUES ('a', 'b', 'R', 'doc-1')")
      ok(store.deleteNode("a"))
      count(s"SELECT count(*) FROM ${config.schema}.kg_edges") shouldBe 0L
      count(s"SELECT count(*) FROM ${config.schema}.kg_node_sources") shouldBe 0L
      count(s"SELECT count(*) FROM ${config.schema}.kg_edge_sources") shouldBe 0L
    }
  }

  test("traverse walks a long cycle once, by depth, in the database") {
    withStore { (store, _) =>
      val ids   = (0 until 300).map(i => f"c$i%03d")
      val edges = ids.indices.map(i => Edge(ids(i), ids((i + 1) % ids.size), "NEXT")).toList
      ok(store.upsertAll(Graph(ids.map(id => id -> Node(id, "C")).toMap, edges)))
      ok(store.traverse("c000", TraversalConfig(direction = Direction.Outgoing))).map(_.id) shouldBe ids
      ok(store.traverse("c000", TraversalConfig(maxDepth = 2, direction = Direction.Incoming))).map(_.id) shouldBe
        Seq("c000", "c299", "c298")
      ok(store.traverse("c000", TraversalConfig(maxDepth = 1))).map(_.id) shouldBe Seq("c000", "c001", "c299")
    }
  }

  test("traverse and schema are in String order, as in every store, where the database's code-point order differs") {
    // U+1F600 is two UTF-16 code units (D83D DE00), so a String sorts it before U+FF21; by code point it sorts after
    val emoji     = "\uD83D\uDE00"
    val fullwidth = "\uFF21"
    emoji.compareTo(fullwidth) should be < 0
    withStore { (store, _) =>
      val graph = Graph(
        Map(
          "r"       -> Node("r", "Root"),
          emoji     -> Node(emoji, emoji, Map("k" -> ujson.Num(1))),
          fullwidth -> Node(fullwidth, fullwidth, Map("k" -> ujson.Num(2)))
        ),
        List(Edge("r", emoji, emoji), Edge("r", fullwidth, fullwidth))
      )
      val memory = new InMemoryGraphStore()
      ok(memory.upsertAll(graph))
      ok(store.upsertAll(graph))

      ok(store.traverse("r")).map(_.id) shouldBe Seq("r", emoji, fullwidth)
      ok(store.traverse("r")) shouldBe ok(memory.traverse("r"))
      ok(store.schema(10)) shouldBe ok(memory.schema(10))
      ok(store.schema(10)).nodeLabels shouldBe Seq("Root", emoji, fullwidth)
      ok(store.loadAll()).nodes shouldBe graph.nodes

      // pages are cut in the database's order, and still hold every node once
      val pages = Iterator
        .iterate(ok(store.loadPage(1)))(page => ok(store.loadPage(1, page.next)))
        .take(3)
        .toVector
      pages.flatMap(_.graph.nodes.keys) should contain theSameElementsAs graph.nodes.keys
      pages.last.next shouldBe None
    }
  }

  test("a call that waits past callTimeout fails, changing nothing") {
    val config = freshConfig().withCallTimeout(300.millis)
    Using.resource(open(config)) { store =>
      ok(store.upsertNode(Node("a", "P", Map("v" -> ujson.Num(1)))))
      PgCheckpointerDb.withConnection { holder =>
        holder.setAutoCommit(false)
        Using.resource(holder.createStatement())(_.execute(s"SELECT * FROM ${config.schema}.kg_nodes FOR UPDATE"))
        val blocked = store.upsertNode(Node("a", "P", Map("v" -> ujson.Num(2))))
        holder.rollback()
        blocked.left.map(_.message).swap.toOption.get should include("Failed to upsert node")
      }
      ok(store.getNode("a")).map(_.properties("v")) shouldBe Some(ujson.Num(1))
    }
  }

  test("extraction and Graph QA run unchanged against the store") {
    withStore { (store, _) =>
      val extraction = ScriptedLLMClient.sequence(
        Reply.text(
          """{"nodes": [{"id": "1", "label": "Person", "properties": {"name": "Alice"}},
            |           {"id": "2", "label": "Organization", "properties": {"name": "Acme"}}],
            | "edges": [{"source": "1", "target": "2", "relationship": "WORKS_FOR", "properties": {}}]}""".stripMargin
        )
      )
      val written =
        ok(new KnowledgeGraphGenerator(extraction, store).extract("Alice works for Acme", DocumentSource("doc")))
      ok(store.loadAll()) shouldBe written
      val alice = written.nodes.values.find(_.label == "Person").map(_.id).get

      val qa = ScriptedLLMClient.sequence(
        Reply.text("""[{"mention": "Alice", "label": "Person"}]"""),
        Reply.text(s"""{"type": "describe_node", "node_id": "$alice", "include_neighbors": true}"""),
        Reply.text("Alice works for Acme.")
      )
      val result = ok(new GraphQAPipeline(qa, store, GraphQAConfig(useRanking = false)).ask("Where does Alice work?"))
      result.answer should include("Acme")
      result.queryResult.nodes.map(_.id) should contain(alice)
      qa.assertExhausted() shouldBe Right(())
    }
  }
}
