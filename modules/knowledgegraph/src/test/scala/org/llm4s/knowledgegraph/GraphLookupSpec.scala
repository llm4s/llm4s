package org.llm4s.knowledgegraph

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** `Graph.findNodesByProperty`, `hasEdge` and `getNeighbors` beyond the happy path. */
class GraphLookupSpec extends AnyFlatSpec with Matchers {

  // Defined before any test is registered, so the class is fully initialised when the tests run
  private def graphOf(nodes: Seq[Node], edges: List[Edge] = Nil): Graph = Graph(nodes.map(n => n.id -> n).toMap, edges)

  private def ids(nodes: Iterable[Node]): Set[String] = nodes.map(_.id).toSet

  private val people = graphOf(
    Seq(
      Node("num", "Person", Map("age" -> ujson.Num(30))),
      Node("str", "Person", Map("age" -> ujson.Str("30"))),
      Node("frac", "Person", Map("age" -> ujson.Num(1.5))),
      Node("bool", "Person", Map("active" -> ujson.Bool(true))),
      Node("null", "Person", Map("age" -> ujson.Null)),
      Node("none", "Person")
    )
  )

  private val nodeA = Node("a", "Person")
  private val nodeB = Node("b", "Person")
  private val nodeC = Node("c", "Person")

  "Graph.findNodesByProperty" should "match a number by its JSON text, not by another spelling" in {
    ids(people.findNodesByProperty("age", "30")) shouldBe Set("num", "str")
    ids(people.findNodesByProperty("age", "30.0")) shouldBe empty
    ids(people.findNodesByProperty("age", "1.5")) shouldBe Set("frac")
  }

  it should "match a boolean as \"true\" and a null as \"null\"" in {
    ids(people.findNodesByProperty("active", "true")) shouldBe Set("bool")
    ids(people.findNodesByProperty("active", "false")) shouldBe empty
    ids(people.findNodesByProperty("age", "null")) shouldBe Set("null")
  }

  it should "match a string property by its text, without JSON quotes" in {
    ids(people.findNodesByProperty("age", "\"30\"")) shouldBe empty
    ids(
      graphOf(Seq(Node("s", "City", Map("name" -> ujson.Str("Paris"))))).findNodesByProperty("name", "Paris")
    ) shouldBe
      Set("s")
  }

  it should "never return a node without the key, and nothing from an empty graph" in {
    ids(people.findNodesByProperty("missing", "30")) shouldBe empty
    ids(people.findNodesByProperty("age", "")) shouldBe empty
    Graph.empty.findNodesByProperty("age", "30") shouldBe Nil
  }

  "Graph.hasEdge" should "follow the edge's direction" in {
    val g = graphOf(Seq(nodeA, nodeB), List(Edge("a", "b", "KNOWS")))

    g.hasEdge("a", "b") shouldBe true
    g.hasEdge("b", "a") shouldBe false
  }

  it should "match the relationship name when one is given" in {
    val g = graphOf(Seq(nodeA, nodeB), List(Edge("a", "b", "KNOWS")))

    g.hasEdge("a", "b", Some("KNOWS")) shouldBe true
    g.hasEdge("a", "b", Some("WORKS_WITH")) shouldBe false
    g.hasEdge("a", "b", Some("knows")) shouldBe false
    g.hasEdge("b", "a", Some("KNOWS")) shouldBe false
  }

  it should "be false for an unknown source or target" in {
    val g = graphOf(Seq(nodeA, nodeB), List(Edge("a", "b", "KNOWS")))

    g.hasEdge("z", "b") shouldBe false
    g.hasEdge("a", "z") shouldBe false
    Graph.empty.hasEdge("a", "b") shouldBe false
  }

  "Graph.getNeighbors" should "return incoming and outgoing neighbours" in {
    val g = graphOf(Seq(nodeA, nodeB, nodeC), List(Edge("a", "b", "KNOWS"), Edge("c", "a", "MANAGES")))

    ids(g.getNeighbors("a")) shouldBe Set("b", "c")
    ids(g.getNeighbors("b")) shouldBe Set("a")
    ids(g.getNeighbors("c")) shouldBe Set("a")
  }

  it should "return the node itself for a self-loop" in {
    val g = graphOf(Seq(nodeA, nodeB), List(Edge("a", "a", "REFERS_TO"), Edge("a", "b", "KNOWS")))

    ids(g.getNeighbors("a")) shouldBe Set("a", "b")
  }

  it should "add no neighbour for an edge whose other end has no node" in {
    // The unchecked constructor: the edges name nodes the graph does not hold
    val g = graphOf(
      Seq(nodeA, nodeB),
      List(Edge("a", "ghost", "KNOWS"), Edge("phantom", "a", "KNOWS"), Edge("a", "b", "KNOWS"))
    )

    g.validate().isLeft shouldBe true
    ids(g.getNeighbors("a")) shouldBe Set("b")
  }

  it should "be empty for a node with no edges or an unknown id" in {
    val g = graphOf(Seq(nodeA, nodeB), List(Edge("a", "b", "KNOWS")))

    graphOf(Seq(nodeA, nodeB, nodeC), List(Edge("a", "b", "KNOWS"))).getNeighbors("c") shouldBe empty
    g.getNeighbors("z") shouldBe empty
  }
}
