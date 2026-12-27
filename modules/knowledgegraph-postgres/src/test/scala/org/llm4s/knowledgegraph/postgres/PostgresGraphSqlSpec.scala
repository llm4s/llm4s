package org.llm4s.knowledgegraph.postgres

import org.llm4s.knowledgegraph.storage.{ Direction, GraphFilter }
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

class PostgresGraphSqlSpec extends AnyFunSuite with Matchers {

  private val sql = new PostgresGraphSql("kg_test")

  test("every table is qualified by the quoted schema") {
    Seq(sql.nodes, sql.edges, sql.nodeSources, sql.edgeSources, sql.version).foreach(_ should startWith("\"kg_test\"."))
    sql.createSchema shouldBe "CREATE SCHEMA IF NOT EXISTS \"kg_test\""
  }

  test("version 1 creates nodes, edges unique on their key and removed with their ends, and the provenance tables") {
    val ddl = sql.createV1.mkString("\n")
    ddl should include("PRIMARY KEY (source, target, relationship)")
    ddl should include("REFERENCES \"kg_test\".kg_nodes (id) ON DELETE CASCADE")
    ddl should include("USING gin (properties jsonb_path_ops)")
    ddl should include("CREATE TABLE IF NOT EXISTS \"kg_test\".kg_node_sources")
    ddl should include("CREATE TABLE IF NOT EXISTS \"kg_test\".kg_edge_sources")
    (ddl should not).include("CREATE EXTENSION")
  }

  test("version 2 adds the words of a node's name, which a build that does not know them cannot leave out") {
    sql.addNameWords.head should include("ADD COLUMN name_words text[] COLLATE \"C\" NOT NULL")
    sql.addNameWords.last should endWith("ALTER COLUMN name_words DROP DEFAULT")
    sql.indexNameWords should endWith("ON \"kg_test\".kg_nodes USING gin (name_words)")
  }

  test("labels, relationship types, property keys and values are parameters, never SQL text") {
    val hostile                       = "x') OR true; DROP TABLE kg_nodes; --"
    val filter                        = GraphFilter(Some(hostile), Some(hostile), Some(hostile), Some(hostile))
    val (nodeSql, nodeParams)         = sql.queryNodes(filter)
    val (edgeSql, edgeParams)         = sql.queryEdges(filter)
    val (pageSql, pageParams)         = sql.pageNodes(filter, after = true)
    val (pageEdgeSql, pageEdgeParams) = sql.pageEdges(filter)
    Seq(nodeSql, edgeSql, pageSql, pageEdgeSql).foreach(_ should not include hostile)
    nodeParams should contain(hostile)
    edgeParams.last shouldBe hostile
    pageParams should contain(hostile)
    pageEdgeParams.last shouldBe hostile
    // one placeholder per parameter (the page queries bind the cursor or the id array and the limit besides)
    nodeSql.count(_ == '?') shouldBe nodeParams.size
    edgeSql.count(_ == '?') shouldBe edgeParams.size
    pageSql.count(_ == '?') shouldBe pageParams.size + 2
    pageEdgeSql.count(_ == '?') shouldBe pageEdgeParams.size + 1
  }

  test("an empty filter has no conditions") {
    sql.queryNodes(GraphFilter()) shouldBe ((
      s"SELECT n.id, n.label, n.properties::text FROM ${sql.nodes} n ORDER BY n.id",
      Nil
    ))
    sql.pageNodes(GraphFilter(), after = false)._1 should endWith("ORDER BY n.id LIMIT ?")
    sql.pageNodes(GraphFilter(), after = true)._1 should include("WHERE n.id > ?")
  }

  test("a property filter compares JSON values: the string, and the value it spells when ujson writes it so") {
    PostgresGraphSql.propertyCandidates("NYC") shouldBe Seq(ujson.Str("NYC"))
    PostgresGraphSql.propertyCandidates("30") shouldBe Seq(ujson.Str("30"), ujson.Num(30))
    PostgresGraphSql.propertyCandidates("1.5") shouldBe Seq(ujson.Str("1.5"), ujson.Num(1.5))
    PostgresGraphSql.propertyCandidates("true") shouldBe Seq(ujson.Str("true"), ujson.Bool(true))
    PostgresGraphSql.propertyCandidates("null") shouldBe Seq(ujson.Str("null"), ujson.Null)
    // "30.0" is not how ujson writes 30, so in memory it matches no number either
    PostgresGraphSql.propertyCandidates("30.0") shouldBe Seq(ujson.Str("30.0"))
    // a JSON string literal is compared as the text it is, quotes included
    PostgresGraphSql.propertyCandidates("\"x\"") shouldBe Seq(ujson.Str("\"x\""))
  }

  test("a deeply nested property value is compared as text, without overflowing the stack") {
    val deep = "[" * 20000 + "]" * 20000
    PostgresGraphSql.propertyCandidates(deep) shouldBe Seq(ujson.Str(deep))
    PostgresGraphSql.propertyCandidates("[[1,2],{\"a\":[3]}]") should have size 2
  }

  test("a property condition binds the containment object, the key and the value for each candidate") {
    val (conditions, params) =
      sql.nodeConditions("n", GraphFilter(propertyKey = Some("age"), propertyValue = Some("30")))
    conditions should have size 1
    conditions.head.count(_ == '?') shouldBe 6
    params shouldBe Seq("""{"age":"30"}""", "age", "\"30\"", """{"age":30}""", "age", "30")
  }

  test("neighbors bind the node id once per direction, three times for Both") {
    sql.neighborsParameters(Direction.Outgoing) shouldBe 1
    sql.neighborsParameters(Direction.Incoming) shouldBe 1
    sql.neighborsParameters(Direction.Both) shouldBe 3
    Seq(Direction.Outgoing, Direction.Incoming, Direction.Both).foreach { d =>
      sql.neighbors(d).count(_ == '?') shouldBe sql.neighborsParameters(d)
    }
  }

  test("traversal is one recursive query with a depth cap and a cycle guard, its steps following the direction") {
    Seq(Direction.Outgoing, Direction.Incoming, Direction.Both).foreach { d =>
      val q = sql.traverse(d)
      q should startWith("WITH RECURSIVE bfs")
      q should include("b.depth < ?")
      q should include("NOT (o.id = ANY (b.seen))")
      q should include("ORDER BY b.depth, n.id")
      q.count(_ == '?') shouldBe 4
    }
    sql.traverse(Direction.Outgoing) should include("e.source = ANY (b.frontier)")
    (sql.traverse(Direction.Outgoing) should not).include("e.target = ANY (b.frontier)")
    sql.traverse(Direction.Incoming) should include("e.target = ANY (b.frontier)")
    (sql.traverse(Direction.Incoming) should not).include("e.source = ANY (b.frontier)")
    sql.traverse(Direction.Both) should (include("e.source = ANY (b.frontier)").and(
      include("e.target = ANY (b.frontier)")
    ))
  }
}
