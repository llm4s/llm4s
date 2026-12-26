package org.llm4s.knowledgegraph.postgres

import org.llm4s.error.ProcessingError
import org.llm4s.knowledgegraph.{ Edge, Graph, Node }
import org.llm4s.knowledgegraph.storage.{
  Direction,
  EdgePattern,
  GraphFilter,
  GraphSchema,
  GraphStats,
  NameLookup,
  TraversalConfig
}
import org.llm4s.security.Secret
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import java.sql.{ BatchUpdateException, SQLException }
import scala.concurrent.duration._

/** [[PostgresGraphStore]] over scripted connections: what it sends, how it maps rows back, and its transactions. */
class PostgresGraphStoreUnitSpec extends AnyFunSuite with Matchers {

  private val config = PostgresGraphStoreConfig(schema = "kg_unit", callTimeout = 1500.millis)
  private val sql    = new PostgresGraphSql("kg_unit")

  /** A store over `db` whose schema is already at the current version; the opening is not recorded. */
  private def storeOver(db: ScriptedPostgres): PostgresGraphStore = {
    val store =
      PostgresGraphStore.create(db.dataSource, ownsDataSource = true, config).fold(e => fail(e.message), identity)
    db.clear()
    store
  }

  private def atVersion(version: Int): PartialFunction[(String, Vector[Any]), Vector[Vector[Any]]] = {
    case (q, Vector(table)) if q == sql.versionTableExists && table == sql.version => Vector(Vector(true))
    case (q, _) if q == sql.readVersion                                            => Vector(Vector(version))
  }

  private def current: PartialFunction[(String, Vector[Any]), Vector[Vector[Any]]] =
    atVersion(PostgresGraphStore.SchemaVersion)

  /** A supplementary character (U+1F600) and one in U+E000..U+FFFF (U+FF21): `String` and code-point order differ. */
  private val emoji     = "\uD83D\uDE00"
  private val fullwidth = "\uFF21"

  private def ok[A](r: org.llm4s.types.Result[A]): A = r.fold(e => fail(s"expected Right, got Left($e)"), identity)

  // ---- opening ----

  test("opening an empty schema creates it at version 2 under the advisory lock, in one committed transaction") {
    val db = new ScriptedPostgres()
    ok(PostgresGraphStore.create(db.dataSource, ownsDataSource = false, config))
    db.made.head shouldBe ((
      "SELECT pg_advisory_xact_lock(hashtextextended(?, 0))",
      Vector("llm4s-knowledgegraph:kg_unit")
    ))
    db.made.last shouldBe (sql.writeVersion -> Vector(2))
    val events = db.eventLog
    events.head should include("SET LOCAL statement_timeout = 1500")
    events.tail shouldBe
      (Seq(sql.createSchema, sql.createVersionTable) ++ sql.createV1 ++ sql.addNameWords ++
        Seq(sql.lockNodes, sql.indexNameWords, "COMMIT"))
  }

  test("opening a schema at the current version runs no DDL: it reads the version and nothing else") {
    val db = new ScriptedPostgres(current)
    ok(PostgresGraphStore.create(db.dataSource, ownsDataSource = false, config))
    db.eventLog shouldBe Vector(PostgresGraphStore.beginSchema(config), "COMMIT")
    db.made shouldBe Vector(
      "SELECT pg_advisory_xact_lock(hashtextextended(?, 0))" -> Vector("llm4s-knowledgegraph:kg_unit"),
      sql.versionTableExists                                 -> Vector(sql.version),
      sql.readVersion                                        -> Vector.empty
    )
  }

  test("the version table is looked for before it is read, so a schema without one is not an error") {
    val db =
      new ScriptedPostgres(failing = Map(sql.readVersion -> new SQLException("relation does not exist", "42P01")))
    ok(PostgresGraphStore.create(db.dataSource, ownsDataSource = false, config))
    db.made.map(_._1) should contain(sql.versionTableExists)
    db.made.map(_._1) should not contain sql.readVersion
    db.eventLog should contain(sql.createVersionTable)
  }

  test("a schema that exists without graph tables gets the tables, and is not created again") {
    val db = new ScriptedPostgres({ case (q, Vector("kg_unit")) if q == sql.schemaExists => Vector(Vector(true)) })
    ok(PostgresGraphStore.create(db.dataSource, ownsDataSource = false, config))
    db.eventLog should not contain sql.createSchema
    db.eventLog should contain allElementsOf (sql.createVersionTable +: sql.createV1)
    db.made.find(_._1 == sql.writeVersion).map(_._2) shouldBe Some(Vector(2))
  }

  private val begin = PostgresGraphStore.beginSchema(config)

  /** A schema at version 1 with these nodes, read a page at a time. */
  private def atVersion1(nodes: Seq[Node]): PartialFunction[(String, Vector[Any]), Vector[Vector[Any]]] = {
    val rows = nodes.map(n => Vector(n.id, n.label, PostgresGraphStore.renderProperties(n.properties))).toVector
    val (firstPage, _) = sql.pageNodes(GraphFilter(), after = false)
    val (nextPage, _)  = sql.pageNodes(GraphFilter(), after = true)
    atVersion(1).orElse {
      case (sql.mayCreateInSchema, _)                       => Vector(Vector(true))
      case (`firstPage`, Vector(limit: Long))               => rows.take(limit.toInt)
      case (`nextPage`, Vector(after: String, limit: Long)) => rows.dropWhile(_.head != after).slice(1, limit.toInt + 1)
    }
  }

  test("a schema at version 1 is upgraded in two transactions: the column, then the words, the index and the version") {
    val nodes = (1 to 2001).map(i => Node(f"n$i%04d", "N", Map("name" -> ujson.Str(s"Firm No. $i"))))
    val db    = new ScriptedPostgres(atVersion1(nodes))
    ok(PostgresGraphStore.create(db.dataSource, ownsDataSource = false, config))
    db.eventLog shouldBe
      (begin +: sql.addNameWords) ++ Vector("COMMIT", begin, sql.lockNodes, sql.indexNameWords, "COMMIT")
    val filled = db.made.collect { case (sql.fillNameWords, params) => params }
    filled shouldBe (1 to 2001).map(i => Vector(Vector(i.toString, "firm", "no"), f"n$i%04d"))
    db.made.last shouldBe (sql.writeVersion -> Vector(2))
  }

  test("an upgrade that stopped after its first transaction goes on with the second") {
    val db = new ScriptedPostgres(atVersion1(Seq(Node("a", "N"))).orElse {
      case (q, Vector(table)) if q == sql.nameWordsExist && table == sql.nodes => Vector(Vector(true))
    })
    ok(PostgresGraphStore.create(db.dataSource, ownsDataSource = false, config))
    db.eventLog shouldBe Vector(begin, "COMMIT", begin, sql.lockNodes, sql.indexNameWords, "COMMIT")
    db.made should contain(sql.fillNameWords -> Vector(Vector("a"), "a"))
  }

  test("an upgrade that another instance finished between the two transactions is not done again") {
    val versions = Iterator(1, 2)
    val db = new ScriptedPostgres({
      case (q, _) if q == sql.versionTableExists => Vector(Vector(true))
      case (q, _) if q == sql.mayCreateInSchema  => Vector(Vector(true))
      case (q, _) if q == sql.readVersion        => Vector(Vector(versions.next()))
    })
    ok(PostgresGraphStore.create(db.dataSource, ownsDataSource = false, config))
    db.eventLog shouldBe (begin +: sql.addNameWords) ++ Vector("COMMIT", begin, "COMMIT")
  }

  test("an upgrade by a role that may not create in the schema is a Left before any change") {
    val db = new ScriptedPostgres(atVersion(1).orElse {
      case (q, Vector(schema)) if q == sql.mayCreateInSchema && schema == config.schema => Vector(Vector(false))
    })
    val refused = PostgresGraphStore.create(db.dataSource, ownsDataSource = false, config)
    refused.left.map(_.message).swap.toOption.get should include("CREATE on the schema: nothing was changed")
    db.eventLog shouldBe Vector(begin, "ROLLBACK")
  }

  test("the schema is read under its lock at read committed, whatever the default of the database is") {
    begin shouldBe "SET TRANSACTION ISOLATION LEVEL READ COMMITTED; " +
      PostgresGraphStore.begin(readOnly = false, config)
  }

  test("an upgrade that fails is a Left, and the version stays") {
    val db = new ScriptedPostgres(
      atVersion1(Seq(Node("a", "N"))),
      failing = Map(sql.indexNameWords -> new SQLException("canceling statement due to statement timeout", "57014"))
    )
    PostgresGraphStore
      .create(db.dataSource, ownsDataSource = true, config)
      .left
      .map(_.message)
      .swap
      .toOption
      .get should include("Failed to create or upgrade schema: a statement was cancelled")
    db.eventLog.last shouldBe "ROLLBACK"
    db.made.map(_._1) should not contain sql.writeVersion
    db.closed shouldBe true
  }

  test("a schema a newer build wrote is refused, rolled back, and an owned pool closed") {
    val db      = new ScriptedPostgres(atVersion(3))
    val refused = PostgresGraphStore.create(db.dataSource, ownsDataSource = true, config)
    refused.left.map(_.message).swap.toOption.get should include("version 3, newer than this build's 2")
    db.eventLog.last shouldBe "ROLLBACK"
    db.closed shouldBe true
  }

  test("a database that cannot be reached, or a schema that cannot be created, is a Left from the factory") {
    val down = new ScriptedPostgres()
    down.unreachable = true
    PostgresGraphStore
      .create(down.dataSource, ownsDataSource = true, config)
      .left
      .map(_.message)
      .swap
      .toOption
      .get should
      include("Connection refused")
    down.closed shouldBe true

    val denied = new ScriptedPostgres(failing = Map("CREATE SCHEMA" -> new SQLException("permission denied", "42501")))
    PostgresGraphStore
      .create(denied.dataSource, ownsDataSource = false, config)
      .left
      .map(_.message)
      .swap
      .toOption
      .get should
      include("permission denied")
    denied.closed shouldBe false
  }

  test("open with an unusable URL is a Left, not an exception") {
    PostgresGraphStore.open("not-a-jdbc-url", "u", Secret("p"), config) shouldBe a[Left[_, _]]
  }

  test("a caller's pool is left open on close; the store's own is closed") {
    val shared = new ScriptedPostgres(current)
    PostgresGraphStore.create(shared.dataSource, ownsDataSource = false, config).map(_.close())
    shared.closed shouldBe false
    val own = new ScriptedPostgres(current)
    storeOver(own).close()
    own.closed shouldBe true
  }

  // ---- calls ----

  test("a write runs in a transaction bounded by the call timeout and is committed") {
    val db    = new ScriptedPostgres(current)
    val store = storeOver(db)
    ok(store.upsertNode(Node("a", "Person", Map("name" -> ujson.Str("Ada L. Ada")))))
    db.made shouldBe Vector(sql.upsertNode -> Vector("a", "Person", """{"name":"Ada L. Ada"}""", Vector("ada", "l")))
    db.eventLog shouldBe Vector(PostgresGraphStore.begin(readOnly = false, config), "COMMIT")
    PostgresGraphStore.begin(readOnly = false, config) shouldBe
      "SET LOCAL statement_timeout = 1500; SET LOCAL lock_timeout = 1500; " +
      "SET LOCAL idle_in_transaction_session_timeout = 1500"
  }

  test("a snapshot read is repeatable-read and read-only") {
    PostgresGraphStore.begin(readOnly = true, config) should
      startWith("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY; SET LOCAL statement_timeout = 1500")
    val db = new ScriptedPostgres(current)
    ok(storeOver(db).loadAll()) shouldBe Graph.empty
    db.eventLog.head shouldBe PostgresGraphStore.begin(readOnly = true, config)
  }

  test("a failing statement is rolled back and a Left naming the operation") {
    val db =
      new ScriptedPostgres(current, failing = Map("DELETE FROM" -> new SQLException("disk full", "53100")))
    val store = storeOver(db)
    store.deleteNode("a").left.map(_.message).swap.toOption.get should include("Failed to delete node: disk full")
    db.eventLog.last shouldBe "ROLLBACK"
  }

  test("a call cancelled by the statement timeout says so") {
    val db = new ScriptedPostgres(
      current,
      failing = Map("kg_edges e" -> new SQLException("canceling statement due to statement timeout", "57014"))
    )
    storeOver(db).traverse("a").left.map(_.message).swap.toOption.get should
      include("passed the statement timeout (callTimeout), or a cancel was requested")
  }

  test("a lock wait or an idle transaction past the call timeout names callTimeout") {
    Seq("55P03" -> "waiting for a lock (callTimeout)", "25P03" -> "timed out (callTimeout)").foreach {
      case (state, expected) =>
        val db = new ScriptedPostgres(current, failing = Map("INSERT INTO" -> new SQLException("raw", state)))
        storeOver(db).upsertNode(Node("a", "P")).left.map(_.message).swap.toOption.get should include(expected)
    }
  }

  test("a connection is given back with the auto-commit mode it came with") {
    Seq(true, false).foreach { mode =>
      val db    = new ScriptedPostgres(current)
      val store = storeOver(db)
      db.autoCommit = mode
      ok(store.upsertNode(Node("a", "P")))
      db.autoCommit shouldBe mode
    }
  }

  test("a failed commit is a Left") {
    val db    = new ScriptedPostgres(current)
    val store = storeOver(db)
    db.failCommit = Some(new SQLException("connection reset", "08006"))
    store.deleteEdge("a", "b", "R").left.map(_.message).swap.toOption.get should include("connection reset")
  }

  test("an edge whose end is not stored is a Left naming it; a blank relationship type never reaches the database") {
    val db = new ScriptedPostgres(
      current,
      failing = Map("INSERT INTO \"kg_unit\".kg_edges" -> new SQLException("violates foreign key", "23503"))
    )
    val store = storeOver(db)
    store.upsertEdge(Edge("a", "b", "KNOWS")).left.map(_.message).swap.toOption.get should
      include("Source or target node does not exist: 'a' -[KNOWS]-> 'b'")
    db.clear()
    store.upsertEdge(Edge("a", "b", " ")) shouldBe a[Left[_, _]]
    db.eventLog shouldBe empty
  }

  test("upsertAll checks the outside ends, then writes nodes by id and combined edges by key in one transaction") {
    val db    = new ScriptedPostgres(current.orElse { case (q, _) if q == sql.existingIds => Vector(Vector("z")) })
    val store = storeOver(db)
    val graph = Graph(
      Map("b" -> Node("b", "P"), "a" -> Node("a", "P")),
      List(
        Edge("a", "z", "S"),
        Edge("a", "b", "R", Map("x" -> ujson.Num(1))),
        Edge("a", "b", "R", Map("y" -> ujson.Num(2)))
      )
    )
    ok(store.upsertAll(graph))
    db.made shouldBe Vector(
      sql.existingIds -> Vector(Vector("z")),
      sql.upsertNode  -> Vector("a", "P", "{}", Vector("a")),
      sql.upsertNode  -> Vector("b", "P", "{}", Vector("b")),
      sql.upsertEdge  -> Vector("a", "b", "R", """{"x":1,"y":2}"""),
      sql.upsertEdge  -> Vector("a", "z", "S", "{}")
    )
    db.eventLog.last shouldBe "COMMIT"
  }

  test("upsertAll with an end in neither the graph nor the store writes nothing and rolls back") {
    val db    = new ScriptedPostgres(current)
    val store = storeOver(db)
    store
      .upsertAll(Graph(Map("a" -> Node("a", "P")), List(Edge("a", "ghost", "R"))))
      .left
      .map(_.message)
      .swap
      .toOption
      .get should
      include("'ghost'")
    db.made.map(_._1) shouldBe Vector(sql.existingIds)
    db.eventLog.last shouldBe "ROLLBACK"
  }

  test("upsertAll with an outside end deleted after it was checked is a Left saying so, not a raw database error") {
    val db = new ScriptedPostgres(
      current.orElse { case (q, _) if q == sql.existingIds => Vector(Vector("z")) },
      failing = Map("INSERT INTO \"kg_unit\".kg_edges" -> new SQLException("violates foreign key", "23503"))
    )
    val store = storeOver(db)
    store
      .upsertAll(Graph(Map("a" -> Node("a", "P")), List(Edge("a", "z", "R"))))
      .left
      .map(_.message)
      .swap
      .toOption
      .get should
      include("An edge end is in neither the graph nor the store")
    db.eventLog.last shouldBe "ROLLBACK"
  }

  test("upsertAll refuses a blank relationship type, and an empty graph, without a transaction") {
    val db    = new ScriptedPostgres(current)
    val store = storeOver(db)
    store.upsertAll(Graph(Map("a" -> Node("a", "P")), List(Edge("a", "a", "")))) shouldBe a[Left[_, _]]
    ok(store.upsertAll(Graph.empty))
    db.eventLog shouldBe empty
  }

  // ---- reads mapped back ----

  test("getNode and getNeighbors map rows to nodes and edges, properties from JSON") {
    val db = new ScriptedPostgres(current.orElse {
      case (q, Vector("a")) if q == sql.getNode =>
        Vector(Vector("a", "Person", """{"name":"Alice","n":1.5,"ok":true}"""))
      case (q, Vector("a", "a", "a")) if q == sql.neighbors(Direction.Both) =>
        Vector(Vector("a", "b", "KNOWS", "{}", "b", "Person", "{}"))
    })
    val store = storeOver(db)
    ok(store.getNode("a")) shouldBe Some(
      Node("a", "Person", Map("name" -> ujson.Str("Alice"), "n" -> ujson.Num(1.5), "ok" -> ujson.Bool(true)))
    )
    ok(store.getNode("missing")) shouldBe None
    ok(store.getNeighbors("a")).map(p => (p.edge, p.node)) shouldBe Seq((Edge("a", "b", "KNOWS"), Node("b", "Person")))
  }

  test("findByName sends the names that have words in one query, and puts each row back to its name") {
    val db = new ScriptedPostgres(current.orElse {
      case (q, _) if q == sql.findByName =>
        Vector(
          Vector(2L, 3, "c", "N", "{}"),
          Vector(1L, 1, fullwidth, "N", "{}"),
          Vector(1L, 1, emoji, "N", "{}"),
          Vector(2L, 2, "z", "N", "{}")
        )
    })
    val store = storeOver(db)
    val found = ok(store.findByName(NameLookup(Seq("Acme", "???", "corp acme", "nobody"), limit = 7)))
    // nodes with equally many words are in String order, where the database's code-point order differs
    found.map(_.map(_.id)) shouldBe Seq(Seq(emoji, fullwidth), Nil, Seq("z", "c"), Nil)
    db.made shouldBe Vector(sql.findByName -> Vector(Vector("acme", "corp acme", "nobody"), 7L))
  }

  test("findByName without a word to look for, or with a limit below 1, sends nothing") {
    val db    = new ScriptedPostgres(current)
    val store = storeOver(db)
    ok(store.findByName(NameLookup(Seq("???", "")))) shouldBe Seq(Nil, Nil)
    ok(store.findByName(NameLookup(Nil))) shouldBe Nil
    store.findByName(NameLookup(Seq("acme"), limit = 0)) shouldBe a[Left[_, _]]
    db.eventLog shouldBe empty
  }

  test("traverse binds the visited ids, the start and the depth cap, and returns the rows by depth") {
    val q = sql.traverse(Direction.Outgoing)
    val db = new ScriptedPostgres(current.orElse { case (`q`, _) =>
      Vector(Vector(0, "a", "P", "{}"), Vector(1, "b", "P", "{}"), Vector(1, "c", "P", "{}"))
    })
    val store = storeOver(db)
    val nodes =
      ok(store.traverse("a", TraversalConfig(maxDepth = 2, direction = Direction.Outgoing, visitedNodeIds = Set("x"))))
    nodes.map(_.id) shouldBe Seq("a", "b", "c")
    db.made.find(_._1 == q).map(_._2) shouldBe Some(Vector(Vector("x"), "a", Vector("x"), 2))
  }

  test("traverse orders a depth's ids as Strings, where the database's code-point order differs") {
    emoji.compareTo(fullwidth) should be < 0
    emoji.codePointAt(0) should be > fullwidth.codePointAt(0)
    val q = sql.traverse(Direction.Both)
    // by depth, then by code point: what `ORDER BY b.depth, n.id` returns under COLLATE "C"
    val db = new ScriptedPostgres(current.orElse { case (`q`, _) =>
      Vector(
        Vector(0, "z", "P", "{}"),
        Vector(1, "a", "P", "{}"),
        Vector(1, fullwidth, "P", "{}"),
        Vector(1, emoji, "P", "{}"),
        Vector(2, "b", "P", "{}")
      )
    })
    ok(storeOver(db).traverse("z")).map(_.id) shouldBe Seq("z", "a", emoji, fullwidth, "b")
  }

  test("query checks its filter first, then reads nodes and edges in one snapshot") {
    val db    = new ScriptedPostgres(current)
    val store = storeOver(db)
    store.query(GraphFilter(propertyKey = Some("k"))) shouldBe a[Left[_, _]]
    store.query(GraphFilter(relationshipType = Some(" "))) shouldBe a[Left[_, _]]
    db.eventLog shouldBe empty
    ok(store.query(GraphFilter(nodeLabel = Some("P")))) shouldBe Graph.empty
    db.made.map(_._1) shouldBe Vector(
      sql.queryNodes(GraphFilter(nodeLabel = Some("P")))._1,
      sql.queryEdges(GraphFilter(nodeLabel = Some("P")))._1
    )
  }

  test("queryPage asks for one row past the limit, and sets the cursor only when there is one") {
    val (pageSql, _) = sql.pageNodes(GraphFilter(), after = true)
    val (edgeSql, _) = sql.pageEdges(GraphFilter())
    val db = new ScriptedPostgres(current.orElse {
      case (`pageSql`, _) => Vector(Vector("b", "P", "{}"), Vector("c", "P", "{}"), Vector("d", "P", "{}"))
      case (`edgeSql`, _) => Vector(Vector("b", "c", "R", "{}"))
    })
    val store = storeOver(db)
    val page  = ok(store.loadPage(2, Some("a")))
    page.graph.nodes.keySet shouldBe Set("b", "c")
    page.graph.edges shouldBe List(Edge("b", "c", "R"))
    page.next shouldBe Some("c")
    db.made.find(_._1 == pageSql).map(_._2) shouldBe Some(Vector("a", 3L))
    db.made.find(_._1 == edgeSql).map(_._2) shouldBe Some(Vector(Vector("b", "c")))

    ok(store.loadPage(5, Some("a"))).next shouldBe None
    store.loadPage(0) shouldBe a[Left[_, _]]
  }

  test("an empty page reads no edges, and Int.MaxValue does not overflow the row limit") {
    val db    = new ScriptedPostgres(current)
    val store = storeOver(db)
    ok(store.loadPage(Int.MaxValue)) shouldBe org.llm4s.knowledgegraph.storage.GraphPage(Graph.empty, None)
    db.made.map(_._2.last) shouldBe Vector(Int.MaxValue.toLong + 1)
  }

  test("stats maps counts to 2E/V and the densest node") {
    val db = new ScriptedPostgres(current.orElse { case (q, _) if q == sql.stats => Vector(Vector(4L, 3L, "b")) })
    ok(storeOver(db).stats()) shouldBe GraphStats(4L, 3L, 1.5, Some("b"))
    val empty = new ScriptedPostgres(current.orElse { case (q, _) if q == sql.stats => Vector(Vector(0L, 0L, null)) })
    ok(storeOver(empty).stats()) shouldBe GraphStats(0L, 0L, 0.0, None)
  }

  test("schema reads bounded vocabularies and reports truncation") {
    val db = new ScriptedPostgres(current.orElse {
      case (q, Vector(2L)) if q == sql.schemaLabels        => Vector(Vector("A"), Vector("B"))
      case (q, _) if q == sql.schemaSampleNodes            => Vector(Vector("A", """{"z":1,"a":2}"""))
      case (q, Vector(2L)) if q == sql.schemaRelationships => Vector(Vector("R"))
      case (q, _) if q == sql.schemaPatterns               => Vector(Vector("R", "A", "A"))
    })
    ok(storeOver(db).schema(1)) shouldBe GraphSchema(
      Seq("A"),
      Seq("R"),
      Map("A" -> Seq("a")),
      Seq(EdgePattern("A", "R", "A")),
      labelsTruncated = true,
      relationshipTypesTruncated = false
    )
    storeOver(db).schema(0) shouldBe a[Left[_, _]]
  }

  test("schema lists labels, relationship types and their patterns in String order") {
    val db = new ScriptedPostgres(current.orElse {
      case (q, _) if q == sql.schemaLabels        => Vector(Vector(fullwidth), Vector(emoji))
      case (q, _) if q == sql.schemaRelationships => Vector(Vector(fullwidth), Vector(emoji))
      case (q, _) if q == sql.schemaPatterns =>
        Vector(Vector(fullwidth, fullwidth, emoji), Vector(emoji, emoji, fullwidth))
    })
    val schema = ok(storeOver(db).schema(5))
    schema.nodeLabels shouldBe Seq(emoji, fullwidth)
    schema.relationshipTypes shouldBe Seq(emoji, fullwidth)
    schema.edgePatterns shouldBe Seq(EdgePattern(emoji, emoji, fullwidth), EdgePattern(fullwidth, fullwidth, emoji))
  }

  test("an empty store's schema runs no sample queries") {
    val db = new ScriptedPostgres(current)
    ok(storeOver(db).schema(5)) shouldBe GraphSchema.empty
    db.made.map(_._1) shouldBe Vector(sql.schemaLabels, sql.schemaRelationships)
  }

  test("failures carry the cause and the SQLSTATE is found through wrappers") {
    val e = new RuntimeException("wrapped", new SQLException("x", "23503"))
    PostgresGraphStore.sqlState(e) shouldBe Some("23503")
    PostgresGraphStore.sqlState(new RuntimeException("plain")) shouldBe None
    PostgresGraphStore.failure("op", new RuntimeException()) match {
      case p: ProcessingError =>
        p.message should include("Failed to op: RuntimeException")
        p.cause shouldBe defined
    }
  }

  test("a failed batch is reported with the server's error, without the nodes it was writing (#4367)") {
    val server = new SQLException(
      "ERROR: unsupported Unicode escape sequence\n  Where: JSON data, line 1: {\"owner\":\"PROPSECRET...",
      "22P05"
    )
    val batch = new BatchUpdateException(
      "Batch entry 0 INSERT INTO kg_nodes VALUES (('IDSECRET'), ('P'), ('{\"owner\":\"PROPSECRET\"}')::jsonb) was aborted",
      Array.empty[Int]
    )
    batch.setNextException(server)
    val db   = new ScriptedPostgres(current, failing = Map("INSERT INTO \"kg_unit\".kg_nodes" -> batch))
    val node = Node("IDSECRET", "P", Map("owner" -> ujson.Str("PROPSECRET")))

    storeOver(db).upsertAll(Graph(Map(node.id -> node), Nil)) match {
      case Left(e: ProcessingError) =>
        e.message should endWith("ERROR: unsupported Unicode escape sequence")
        e.cause.flatMap(PostgresGraphStore.sqlState) shouldBe Some("22P05")
        (e.formatted should not).include("IDSECRET")
        (e.formatted should not).include("PROPSECRET")
      case other => fail(s"expected a ProcessingError, got $other")
    }
  }

  test("properties round-trip through their JSON text, and non-object JSON reads as no properties") {
    val props = Map("s" -> ujson.Str("x"), "a" -> ujson.Arr(1, "two"), "o" -> ujson.Obj("k" -> ujson.Null))
    PostgresGraphStore.readProperties(PostgresGraphStore.renderProperties(props)) shouldBe props
    PostgresGraphStore.readProperties("[1]") shouldBe Map.empty
  }
}
