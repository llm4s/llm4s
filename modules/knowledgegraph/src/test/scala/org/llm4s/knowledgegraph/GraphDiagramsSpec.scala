package org.llm4s.knowledgegraph

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class GraphDiagramsSpec extends AnyFlatSpec with Matchers {

  private val alice = Node("alice", "Person")
  private val acme  = Node("acme", "Organization")

  private def graph(nodes: Node*)(edges: Edge*): Graph =
    Graph(nodes.map(n => n.id -> n).toMap, edges.toList)

  "Graph.toMermaid" should "render an empty graph as just the header" in {
    Graph.empty.toMermaid shouldBe "flowchart LR"
    Graph.empty.toDot shouldBe "digraph G {\n}"
  }

  it should "render a small graph exactly" in {
    val g = graph(alice, acme)(Edge("alice", "acme", "WORKS_FOR"))
    g.toMermaid shouldBe
      """flowchart LR
        |  n0["acme (Organization)"]
        |  n1["alice (Person)"]
        |  n1 -->|"WORKS_FOR"| n0""".stripMargin
  }

  it should "order nodes by id, whatever order they were added in" in {
    val a = graph(alice, acme)(Edge("alice", "acme", "WORKS_FOR"))
    val b = graph(acme, alice)(Edge("alice", "acme", "WORKS_FOR"))
    a.toMermaid shouldBe b.toMermaid
    a.toDot shouldBe b.toDot
  }

  it should "draw each of several edges between the same pair, in edge-list order" in {
    val g = graph(alice, acme)(Edge("alice", "acme", "WORKS_FOR"), Edge("alice", "acme", "ADVISES"))
    g.toMermaid shouldBe
      """flowchart LR
        |  n0["acme (Organization)"]
        |  n1["alice (Person)"]
        |  n1 -->|"WORKS_FOR"| n0
        |  n1 -->|"ADVISES"| n0""".stripMargin
  }

  it should "draw a self-loop" in {
    graph(alice)(Edge("alice", "alice", "KNOWS")).toMermaid shouldBe
      """flowchart LR
        |  n0["alice (Person)"]
        |  n0 -->|"KNOWS"| n0""".stripMargin
  }

  it should "skip an edge whose endpoint is not a node" in {
    val g = graph(alice)(Edge("alice", "ghost", "KNOWS"))
    g.toMermaid shouldBe """flowchart LR
                           |  n0["alice (Person)"]""".stripMargin
    g.toDot shouldBe """digraph G {
                       |  "alice" [label="alice (Person)"];
                       |}""".stripMargin
  }

  it should "escape every character that could break out of a quoted label, in both formats" in {
    val hostile = "a#b<c>d\"e&f\\g\nh"
    val g       = graph(Node(hostile, "P#erson\nX"))(Edge(hostile, hostile, "R#1\nR2"))
    g.toMermaid shouldBe
      """flowchart LR
        |  n0["a#35;b#lt;c#gt;d#quot;e#amp;f\g h (P#35;erson X)"]
        |  n0 -->|"R#35;1 R2"| n0""".stripMargin
    g.toDot shouldBe
      """digraph G {
        |  "a#b<c>d\"e&f\\g\nh" [label="a#b<c>d\"e&f\\g\nh (P#erson\nX)"];
        |  "a#b<c>d\"e&f\\g\nh" -> "a#b<c>d\"e&f\\g\nh" [label="R#1\nR2"];
        |}""".stripMargin
  }

  it should "render nodes and edges of a real graph in DOT" in {
    val g = graph(alice, acme)(Edge("alice", "acme", "WORKS_FOR"))
    g.toDot shouldBe
      """digraph G {
        |  "acme" [label="acme (Organization)"];
        |  "alice" [label="alice (Person)"];
        |  "alice" -> "acme" [label="WORKS_FOR"];
        |}""".stripMargin
  }
}
