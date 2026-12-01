package org.llm4s.knowledgegraph.query

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

/** A model-written native query that can write is refused (#2982). */
class NativeQueryReadOnlySpec extends AnyFunSuite with Matchers {

  private def readOnly(language: QueryLanguage, query: String): Boolean =
    NativeQuery(language, query).readOnly.isRight

  test("Cypher write clauses are refused, in any case") {
    Seq(
      "MATCH (n) DETACH DELETE n",
      "CREATE (n:Person {name: 'x'})",
      "MATCH (n) SET n.admin = true RETURN n",
      "MERGE (n:A) RETURN n",
      "match (n) remove n.name",
      "DROP INDEX idx",
      "CALL apoc.periodic.iterate('MATCH (n) RETURN n', 'DELETE n', {})",
      "LOAD CSV FROM 'file:///x.csv' AS row RETURN row",
      "MATCH (n) FOREACH (x IN [1] | SET n.y = x)",
      "MATCH (n) RETURN n UNION MATCH (m) DELETE m"
    ).foreach(q => withClue(q)(readOnly(QueryLanguage.Cypher, q) shouldBe false))
  }

  test("Cypher reads pass, with write words inside strings, comments, identifiers and property names") {
    Seq(
      "MATCH (p:Person {name: 'Alice'}) RETURN p",
      "MATCH (n) WHERE n.title = 'How to DELETE a file' RETURN n",
      "MATCH (n) WHERE n.note = \"SET it \\\" DELETE\" RETURN n",
      "MATCH (n) // CREATE nothing\nRETURN n",
      "MATCH (n) /* DETACH DELETE n */ RETURN n",
      "MATCH (n:`CREATE`) RETURN n.set, n.remove",
      "MATCH (n) WHERE n.x = $create RETURN n SKIP 0 LIMIT 5",
      "MATCH (a)-[:CREATED]->(b) RETURN a, b"
    ).foreach(q => withClue(q)(readOnly(QueryLanguage.Cypher, q) shouldBe true))
  }

  test("Gremlin write steps, lambdas, several statements and a script beyond g are refused") {
    Seq(
      "g.addV('Person').property('name', 'x')",
      "g.V().drop()",
      "g.V().has('name', 'a').property('admin', true)",
      "g.E().hasLabel('KNOWS').drop().iterate()",
      "g.V().map{ it.get().remove() }",
      "g.V(); System.exit(0)",
      "graph.traversal().V().drop()",
      "g.V().sideEffect(addE('x'))",
      "g.io('file.xml').read()",
      "g.V(new java.io.File('/')).toList()"
    ).foreach(q => withClue(q)(readOnly(QueryLanguage.Gremlin, q) shouldBe false))
  }

  test("Gremlin reads pass, with write words inside strings") {
    Seq(
      "g.V().hasLabel('Person').has('name','Alice')",
      "g.V().has('note', 'drop() it').values('name')",
      "g.V().properties('name').value()",
      "g.V('alice').out('KNOWS').valueMap(true)"
    ).foreach(q => withClue(q)(readOnly(QueryLanguage.Gremlin, q) shouldBe true))
  }

  test("SPARQL update operations are refused") {
    Seq(
      "INSERT DATA { <http://x/a> <http://x/p> 'v' }",
      "DELETE WHERE { ?s ?p ?o }",
      "PREFIX : <http://x/> WITH <http://x/g> DELETE { ?s :p ?o } WHERE { ?s :p ?o }",
      "CLEAR ALL",
      "DROP GRAPH <http://x/g>",
      "LOAD <http://x/data.ttl>",
      "COPY DEFAULT TO <http://x/g>"
    ).foreach(q => withClue(q)(readOnly(QueryLanguage.SPARQL, q) shouldBe false))
  }

  test("SPARQL reads pass, with update words in variables, prefixed names, IRIs, strings and comments") {
    Seq(
      "SELECT ?s WHERE { ?s rdf:type :Person ; :name 'Alice' }",
      "SELECT ?delete ?add WHERE { ?delete ex:insert ?add }",
      "PREFIX add: <http://x/add/> SELECT ?s WHERE { ?s add:clear ?o }",
      "SELECT ?s WHERE { ?s <http://x/delete> ?o } # DELETE everything",
      "SELECT ?s WHERE { ?s :note \"\"\"DROP ALL\"\"\" }",
      "SELECT ?s WHERE { ?s :n ?n FILTER(?n < 5 && ?n > 1) }"
    ).foreach(q => withClue(q)(readOnly(QueryLanguage.SPARQL, q) shouldBe true))
  }

  test("the generator refuses a query that writes, naming the clause") {
    val llm    = new ScriptedLLM("""{"query": "MATCH (n) DETACH DELETE n", "explanation": "find people"}""")
    val result = new NativeQueryGenerator(llm).generate("Find everyone", QueryLanguage.Cypher)
    result.isLeft shouldBe true
    result.left.toOption.get.message should (include("DETACH").and(include("DELETE")))
  }

  // ─── Codex round 1: ways around the lexical check ────────────────────────────────────────

  test("Gremlin-Groovy quoted method calls, closures and other escapes are refused") {
    Seq(
      "g.V().'drop'().iterate()",
      "g.V() . \"drop\" ()",
      "g.V().'property'('admin', true)",
      "g.V().sideEffect{ it.get().remove() }",
      "g.V().map{ it }",
      "g.V().filter { true }",
      "g.inject(1)",
      "g.V().call('tinker.search')",
      "g.with('evaluationTimeout', 0).V()",
      "g.withSideEffect('a', []).V()",
      "g.io('graph.json').write().iterate()",
      "g.V().mergeV([name: 'x'])",
      "g.mergeE([(T.label): 'KNOWS'])",
      "g.tx().commit()",
      "g.V().program(new PageRankVertexProgram())",
      "g.V().has('name', \"${Runtime.getRuntime().exec('x')}\")",
      "g.V().\\u0064rop()",
      "g.V().&drop",
      "g.V(); g.V().drop()"
    ).foreach(q => withClue(q)(readOnly(QueryLanguage.Gremlin, q) shouldBe false))
  }

  test("Cypher subqueries, APOC, FOREACH, USE, LOAD CSV and backtick-quoted functions are refused") {
    Seq(
      "MATCH (n) CALL { WITH n DETACH DELETE n } RETURN 1",
      "CALL { MATCH (n) RETURN n } RETURN n",
      "RETURN apoc.cypher.runFirstColumnSingle('MATCH (n) DETACH DELETE n RETURN 1', {})",
      "MATCH (n) RETURN `apoc`.`create`.`uuid`()",
      "RETURN `apoc.do.when`(true, 'CREATE (n)', '', {})",
      "MATCH (n) FOREACH (x IN [1] | SET n.y = x)",
      "USE other MATCH (n) RETURN n",
      "load csv from 'https://x/y.csv' as row return row"
    ).foreach(q => withClue(q)(readOnly(QueryLanguage.Cypher, q) shouldBe false))
  }

  test("SPARQL updates, federated calls and \\u escapes are refused") {
    Seq(
      "LOAD <http://x/d.ttl> INTO GRAPH <http://x/g>",
      "CLEAR GRAPH <http://x/g>",
      "CREATE GRAPH <http://x/g>",
      "DROP SILENT ALL",
      "COPY <http://x/a> TO <http://x/b>",
      "MOVE <http://x/a> TO <http://x/b>",
      "ADD <http://x/a> TO <http://x/b>",
      "INSERT DATA { <http://x/a> <http://x/p> 1 }",
      "DELETE DATA { <http://x/a> <http://x/p> 1 }",
      "WITH <http://x/g> DELETE { ?s ?p ?o } INSERT { ?s ?p 2 } WHERE { ?s ?p ?o }",
      "SELECT * WHERE { SERVICE <http://evil/sparql> { ?s ?p ?o } }",
      "SELECT ?s WHERE { ?s ?p '\\u0027 } ; DROP ALL ; #' }",
      "SELECT ?s WHERE { ?s ?p ?o } \\u0044ROP ALL"
    ).foreach(q => withClue(q)(readOnly(QueryLanguage.SPARQL, q) shouldBe false))
  }

  test("ordinary reads still pass the stricter check") {
    readOnly(QueryLanguage.Gremlin, "g.V().has('name', \"Alice\").out('KNOWS').values('name')") shouldBe true
    readOnly(QueryLanguage.Cypher, "MATCH (n:`Person Type`) WHERE n.`full name` = 'A' RETURN n") shouldBe true
    readOnly(QueryLanguage.SPARQL, "SELECT ?s WHERE { ?s <http://x/name> \"Alice\" }") shouldBe true
  }

  // ─── Codex round 2: names that contain a write word are not write clauses ────────────────

  test("SPARQL prefixed names and IRIs holding a write word are one token, and pass") {
    Seq(
      "PREFIX ex: <http://x/> SELECT ?s WHERE { ?s ex:has-service ?o }",
      "SELECT ?s WHERE { ?s ex:delete-date ?d ; ex:add.on ?a ; :drop%20x ?y }",
      "SELECT ?s WHERE { ?s ex:a:load ?o }",
      "SELECT ?s WHERE { ?s <http://x/service-insert> ?o }"
    ).foreach(q => withClue(q)(readOnly(QueryLanguage.SPARQL, q) shouldBe true))
    readOnly(QueryLanguage.SPARQL, "PREFIX ex: <http://x/> DELETE WHERE { ?s ex:p ?o }") shouldBe false
    readOnly(QueryLanguage.SPARQL, "SELECT * WHERE { SERVICE ex:endpoint { ?s ?p ?o } }") shouldBe false
  }

  test("Cypher properties, labels and map keys named like write words pass") {
    Seq(
      "MATCH (n) WHERE n.delete_flag = false RETURN n",
      "MATCH (n:`Create-Event`) RETURN n",
      "MATCH (n) RETURN {set: 1, create: n.create_date, remove: 2} AS m",
      "MATCH (n:Merge)-[:DELETED_BY]->(m) RETURN n.set"
    ).foreach(q => withClue(q)(readOnly(QueryLanguage.Cypher, q) shouldBe true))
    readOnly(QueryLanguage.Cypher, "MATCH (n) SET n:Admin") shouldBe false
    readOnly(QueryLanguage.Cypher, "MATCH (n) SET n += {set: 1}") shouldBe false
  }

  test("Gremlin property names and values named like write steps pass") {
    Seq(
      "g.V().values('drop_date')",
      "g.V().has('merge', 'yes').valueMap('property', 'drop')",
      "g.V().hasLabel('addV').properties('io')"
    ).foreach(q => withClue(q)(readOnly(QueryLanguage.Gremlin, q) shouldBe true))
  }

  // ─── Codex round 3: Gremlin is checked against an allowlist ──────────────────────────────

  test("Gremlin element methods, graph calls and closures outside the allowlist are refused") {
    Seq(
      "g.V().next().remove()",
      "g.V().next().property('x', 1)",
      "g.E().next().remove()",
      "graph.addVertex()",
      "g.V().toList().each{ it.remove() }",
      "g.V().toList().each(x)",
      "g.V().next().getClass()",
      "g.V()\ngraph.addVertex()",
      "g.V(); g.V().next().remove()",
      "g.V().aggregate('x').cap('x')",
      "g.V().has('a', P.gt(1).getClass())",
      "g.V().order().by('age', Order.foo)",
      "g.V() = null",
      ""
    ).foreach(q => withClue(q)(readOnly(QueryLanguage.Gremlin, q) shouldBe false))
  }

  test("representative Gremlin reads pass the allowlist") {
    Seq(
      "g.V().hasLabel('Person').has('age', P.gt(30)).values('name')",
      "g.V('alice').repeat(__.out('KNOWS')).times(2).emit().dedup().limit(10).toList()",
      "g.V().has('name', within('a', 'b')).outE('WORKS_FOR').inV().path().by('name')",
      "g.V().group().by(T.label).by(__.count())",
      "g.V().order().by('age', Order.desc).range(0, 5).elementMap()",
      "g.V().has('name', TextP.containing('Al')).project('n', 'c').by('name').by(__.both().count())",
      "g.V().hasLabel('Person').\n  out('KNOWS').\n  values('name')",
      "g.V().count(); g.E().count()",
      "g.V().has('score', P.between(-1, 2.5)).select(Column.values).unfold()",
      "g.V().choose(__.has('x'), __.constant('y'), __.identity()).fold().next()"
    ).foreach(q => withClue(q)(readOnly(QueryLanguage.Gremlin, q) shouldBe true))
  }

  // ─── Codex: literals the scanner cannot close refuse the query ───────────────────────────

  test("Gremlin triple-quoted, slashy, multi-line and unterminated strings are refused") {
    Seq(
      "g.V().not(__.has('name', '''a'true''')).drop()",
      "g.V().has('name', \"\"\"a\"\"\")",
      "g.V().has('name', /a/)",
      "g.V().has('name', $/a/$)",
      "g.V().has('name', 'a\n').drop()",
      "g.V().has('a').values('b",
      "g.V().count() /* .drop()"
    ).foreach(q => withClue(q)(readOnly(QueryLanguage.Gremlin, q) shouldBe false))
  }

  test("Cypher unterminated strings, identifiers and comments are refused") {
    Seq(
      "MATCH (n) WHERE n.x = 'abc RETURN n",
      "MATCH (n) WHERE n.x = \"abc RETURN n",
      "MATCH (n:`Person RETURN n",
      "MATCH (n) RETURN n /* DETACH DELETE n"
    ).foreach(q => withClue(q)(readOnly(QueryLanguage.Cypher, q) shouldBe false))
  }

  test("SPARQL long strings are read whole; unterminated strings are refused") {
    readOnly(QueryLanguage.SPARQL, "SELECT ?s WHERE { ?s ?p '''it's \"fine\"\nDELETE''' }") shouldBe true
    readOnly(QueryLanguage.SPARQL, "SELECT ?s WHERE { ?s ?p \"\"\"a \\\"\"\" DROP\"\"\" }") shouldBe true
    Seq(
      "SELECT ?s WHERE { ?s ?p 'abc }",
      "SELECT ?s WHERE { ?s ?p 'abc\n' }",
      "SELECT ?s WHERE { ?s ?p '''abc }",
      "SELECT ?s WHERE { ?s ?p '''a''' } ; DROP ALL",
      "SELECT ?s WHERE { ?s ?p '''a'''' } DROP ALL #"
    ).foreach(q => withClue(q)(readOnly(QueryLanguage.SPARQL, q) shouldBe false))
  }

  // ─── Codex: line breaks are CR or LF in every language; other separators refuse ──────────

  test("a line comment ends at CR as well as LF, so what follows it is code") {
    readOnly(QueryLanguage.SPARQL, "SELECT * WHERE { ?s ?p ?o } # c\rDROP ALL") shouldBe false
    readOnly(QueryLanguage.SPARQL, "SELECT * WHERE { ?s ?p ?o } # c\r\nDROP ALL") shouldBe false
    readOnly(QueryLanguage.Cypher, "MATCH (n) RETURN n // c\rDETACH DELETE n") shouldBe false
    readOnly(QueryLanguage.Gremlin, "g.V().count() // c\rg.V().next().remove()") shouldBe false
    readOnly(QueryLanguage.SPARQL, "SELECT * WHERE { ?s ?p ?o } # DROP ALL\r\n") shouldBe true
    readOnly(QueryLanguage.Cypher, "MATCH (n) // DELETE n\r\nRETURN n") shouldBe true
    readOnly(QueryLanguage.Gremlin, "g.V() // .drop()\r\n.count()") shouldBe true
  }

  test("a short string ends at CR as well as LF, so one that crosses a line is unterminated") {
    readOnly(QueryLanguage.SPARQL, "SELECT ?s WHERE { ?s ?p 'a\r' }") shouldBe false
    readOnly(QueryLanguage.Gremlin, "g.V().has('name', 'a\r').count()") shouldBe false
    readOnly(QueryLanguage.SPARQL, "SELECT ?s WHERE { ?s ?p '''a\rb''' }") shouldBe true
  }

  test("NUL, vertical tab, form feed, NEL, line and paragraph separators and non-ASCII spaces refuse the query") {
    for {
      sep      <- Seq('\u0000', '\u000B', '\u000C', '\u0085', ' ', ' ', ' ', '　')
      language <- Seq(QueryLanguage.Cypher, QueryLanguage.Gremlin, QueryLanguage.SPARQL)
    } {
      val q = language match {
        case QueryLanguage.Cypher  => s"MATCH (n) RETURN n // c${sep}x"
        case QueryLanguage.Gremlin => s"g.V().has('a', 'b${sep}c').count()"
        case QueryLanguage.SPARQL  => s"SELECT * WHERE { ?s ?p ?o } # c${sep}x"
      }
      withClue(f"U+${sep.toInt}%04X in $language")(readOnly(language, q) shouldBe false)
    }
  }

  test("SPARQL IRIs stop at control characters and a backslash outside a string is refused") {
    readOnly(QueryLanguage.SPARQL, "SELECT ?s WHERE { ?s <http://x/a\tDROP ALL> ?o }") shouldBe false
    readOnly(QueryLanguage.SPARQL, "SELECT ?s WHERE { ?s ex:a\\-b ?o }") shouldBe false
    readOnly(QueryLanguage.SPARQL, "SELECT ?s WHERE { ?s ?p 'a\\'b' }") shouldBe true
  }

  // ─── coordinator review: numbers, has*, Cypher 25 writes ─────────────────────────────────

  test("a Gremlin number is a numeric literal only, so a member call on it is checked") {
    Seq(
      "g.V().has('x', 0.class.name.execute())",
      "g.V().has('x', 0.sleep(99999999))",
      "g.V().has('x', 0.class.forName('java.lang.Runtime'))",
      "g.V().has('x', 1.5.toString())",
      "g.V().has('x', 0x1F)"
    ).foreach(q => withClue(q)(readOnly(QueryLanguage.Gremlin, q) shouldBe false))
    Seq(
      "g.V().has('x', 1.5)",
      "g.V().has('x', 10L)",
      "g.V().has('x', 1e3)",
      "g.V().has('x', 2.5e-3d)",
      "g.V().range(0, 10)",
      "g.V().has('x', 1_000)"
    ).foreach(q => withClue(q)(readOnly(QueryLanguage.Gremlin, q) shouldBe true))
  }

  test("only the six has steps are allowed, not any name starting with has") {
    readOnly(QueryLanguage.Gremlin, "g.V().hashCode()") shouldBe false
    readOnly(QueryLanguage.Gremlin, "g.V().hasProperty('x')") shouldBe false
    readOnly(
      QueryLanguage.Gremlin,
      "g.V().has('a').hasLabel('L').hasId(1).hasNot('b').properties().hasKey('k').hasValue('v')"
    ) shouldBe true
  }

  test("Cypher 25 INSERT and the ENABLE, DEALLOCATE and REALLOCATE admin writes are refused") {
    Seq(
      "INSERT (n:X)",
      "MATCH (a) INSERT (a)-[:R]->(:B)",
      "ENABLE SERVER 'x'",
      "DEALLOCATE DATABASES FROM SERVER 'x'",
      "REALLOCATE DATABASES"
    ).foreach(q => withClue(q)(readOnly(QueryLanguage.Cypher, q) shouldBe false))
    readOnly(
      QueryLanguage.Cypher,
      "MATCH (n) WHERE n.insert_date > 1 RETURN {insert: 1, enable: n.enable}"
    ) shouldBe true
  }
}
