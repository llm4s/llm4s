package org.llm4s.knowledgegraph.graphrag

import org.llm4s.knowledgegraph.{ Edge, Graph, Node }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * The pure functions GraphRAG's global and local search rank with: `lexicalScore` scores a community against the
 * query, `traverseWithDepth` walks out from the seed nodes and `orderByDepth` orders what the walk reached.
 */
class GraphRAGHelpersSpec extends AnyFlatSpec with Matchers {

  import GraphRAG.{ lexicalScore, orderByDepth, traverseWithDepth }

  // the chain a - b - c - d, each edge pointing right, and e with no edge
  private val chain: Graph = Graph(
    nodes = Seq("a", "b", "c", "d", "e").map(id => id -> Node(id, "Thing")).toMap,
    edges = List(Edge("a", "b", "NEXT"), Edge("b", "c", "NEXT"), Edge("c", "d", "NEXT"))
  )

  "lexicalScore" should "be 1 for identical texts and 0 for texts with no token in common" in {
    lexicalScore("bank fraud", "bank fraud") shouldBe 1.0
    lexicalScore("fraud bank", "bank fraud") shouldBe 1.0
    lexicalScore("bank fraud", "weather report") shouldBe 0.0
  }

  it should "be 0 when either side has no token: empty, only stopwords or only one-letter words" in {
    Seq("", "   ", "the of and", "a b c x").foreach { empty =>
      withClue(s"'$empty': ") {
        lexicalScore(empty, "bank fraud") shouldBe 0.0
        lexicalScore("bank fraud", empty) shouldBe 0.0
        lexicalScore(empty, empty) shouldBe 0.0
      }
    }
  }

  it should "ignore case and punctuation" in {
    lexicalScore("Fintech!", "FINTECH labs") shouldBe lexicalScore("fintech", "fintech labs")
    lexicalScore("fintech", "fintech labs") shouldBe 1 / math.sqrt(1 * 2)
  }

  it should "divide the tokens in common by the geometric mean of the two token counts" in {
    // {bank, fraud} against {bank, loans, fraud, cases}: `and` is a stopword
    lexicalScore("bank fraud", "bank loans and fraud cases") shouldBe 2 / math.sqrt(2 * 4)
  }

  it should "count a token repeated in the text once" in {
    lexicalScore("bank", "bank bank bank") shouldBe 1.0
    lexicalScore("bank fraud", "bank bank fraud loans") shouldBe 2 / math.sqrt(2 * 3)
  }

  "traverseWithDepth" should "give each node within maxDepth of a seed its distance from it" in {
    traverseWithDepth(chain, Set("a"), maxDepth = 2) shouldBe Map("a" -> 0, "b" -> 1, "c" -> 2)
    traverseWithDepth(chain, Set("a"), maxDepth = 5) shouldBe Map("a" -> 0, "b" -> 1, "c" -> 2, "d" -> 3)
  }

  it should "give only the seeds at maxDepth 0" in {
    traverseWithDepth(chain, Set("a", "c"), maxDepth = 0) shouldBe Map("a" -> 0, "c" -> 0)
  }

  it should "follow an edge against its direction too" in {
    traverseWithDepth(chain, Set("d"), maxDepth = 1) shouldBe Map("d" -> 0, "c" -> 1)
    traverseWithDepth(chain, Set("d"), maxDepth = 3) shouldBe Map("d" -> 0, "c" -> 1, "b" -> 2, "a" -> 3)
  }

  it should "ignore a seed that is not in the graph, and reach nothing from no seed" in {
    traverseWithDepth(chain, Set("a", "missing"), maxDepth = 1) shouldBe Map("a" -> 0, "b" -> 1)
    traverseWithDepth(chain, Set("missing"), maxDepth = 3) shouldBe empty
    traverseWithDepth(chain, Set.empty, maxDepth = 3) shouldBe empty
  }

  it should "not leave a node that has no edge" in {
    traverseWithDepth(chain, Set("e"), maxDepth = 3) shouldBe Map("e" -> 0)
  }

  it should "give a node its shortest distance from any seed" in {
    traverseWithDepth(chain, Set("a", "d"), maxDepth = 3) shouldBe Map("a" -> 0, "d" -> 0, "b" -> 1, "c" -> 1)
  }

  "orderByDepth" should "put the seeds first in the given seed order, then order by depth and by id" in {
    // `a` sorts first by id but is the deepest, and the seeds are not in id order
    val depths = Map("z" -> 0, "m" -> 0, "delta" -> 1, "alpha" -> 1, "charlie" -> 1, "bravo" -> 1, "a" -> 2)
    orderByDepth(depths, Seq("z", "m")) shouldBe Seq("z", "m", "alpha", "bravo", "charlie", "delta", "a")
    orderByDepth(depths, Seq("m", "z")) shouldBe Seq("m", "z", "alpha", "bravo", "charlie", "delta", "a")
  }

  it should "order the walk of the chain from its seeds outwards" in {
    val seeds = Seq("d", "a")
    orderByDepth(traverseWithDepth(chain, seeds.toSet, maxDepth = 3), seeds) shouldBe Seq("d", "a", "b", "c")
  }

  "GraphRAG.truncate" should "never split a surrogate pair, dropping one the cut falls inside (#3909)" in {
    val emoji = "\uD83D\uDE00"
    GraphRAG.truncate("a" * 4 + emoji + "b", 5) shouldBe "a" * 4 + "..."
    GraphRAG.truncate("a" * 3 + emoji + "b", 5) shouldBe "a" * 3 + emoji + "..."
    GraphRAG.truncate("a" * 3 + emoji, 5) shouldBe "a" * 3 + emoji
    GraphRAG.truncate("abcdefg", 5) shouldBe "abcde..."
  }
}
