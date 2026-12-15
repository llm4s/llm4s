package org.llm4s.knowledgegraph.query

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * [[GraphQAConfig]] (#3887): its defaults, and that each `with*` setter changes its own field and nothing else. Every
 * value set below differs from every `Int` field's default, so a setter that wrote the wrong field shows.
 */
class GraphQAConfigSpec extends AnyFlatSpec with Matchers {

  "GraphQAConfig()" should "have the documented defaults" in {
    val c = GraphQAConfig()
    (c.maxHops, c.maxContextNodes, c.maxContextEdges) shouldBe ((3, 50, 100))
    (c.useRanking, c.rankingAlgorithm, c.includeCitations) shouldBe ((true, RankingAlgorithm.PageRank, true))
    c.temperature shouldBe 0.2
    c.maxQueryDepth shouldBe GraphQueryExecutor.DefaultMaxDepth
    c.maxCompositeSteps shouldBe GraphQueryExecutor.DefaultMaxCompositeSteps
    c.maxPaths shouldBe GraphQueryExecutor.DefaultMaxPaths
    (c.maxEntities, c.maxPropertyChars, c.maxContextTokens) shouldBe ((10, 500, None))
    (c.maxNodeCitations, c.maxEdgeCitations) shouldBe ((20, 20))
  }

  "Each setter" should "change only its own field" in {
    val c = GraphQAConfig()
    c.withMaxHops(7) shouldBe GraphQAConfig(maxHops = 7)
    c.withMaxContextNodes(61) shouldBe GraphQAConfig(maxContextNodes = 61)
    c.withMaxContextEdges(107) shouldBe GraphQAConfig(maxContextEdges = 107)
    c.withUseRanking(false) shouldBe GraphQAConfig(useRanking = false)
    c.withRankingAlgorithm(RankingAlgorithm.DegreeCentrality) shouldBe
      GraphQAConfig(rankingAlgorithm = RankingAlgorithm.DegreeCentrality)
    c.withIncludeCitations(false) shouldBe GraphQAConfig(includeCitations = false)
    c.withTemperature(0.9) shouldBe GraphQAConfig(temperature = 0.9)
    c.withMaxQueryDepth(13) shouldBe GraphQAConfig(maxQueryDepth = 13)
    c.withMaxCompositeSteps(17) shouldBe GraphQAConfig(maxCompositeSteps = 17)
    c.withMaxPaths(19) shouldBe GraphQAConfig(maxPaths = 19)
    c.withMaxEntities(23) shouldBe GraphQAConfig(maxEntities = 23)
    c.withMaxPropertyChars(501) shouldBe GraphQAConfig(maxPropertyChars = 501)
    c.withMaxNodeCitations(29) shouldBe GraphQAConfig(maxNodeCitations = 29)
    c.withMaxEdgeCitations(31) shouldBe GraphQAConfig(maxEdgeCitations = 31)
  }

  it should "set maxContextTokens by value or Option, and clear it with None" in {
    val budget = GraphQAConfig().withMaxContextTokens(4000)
    budget shouldBe GraphQAConfig(maxContextTokens = Some(4000))
    GraphQAConfig().withMaxContextTokens(Some(4000)) shouldBe budget
    budget.withMaxContextTokens(None) shouldBe GraphQAConfig()
  }

  it should "keep the fields already set when another is changed" in {
    val tuned = GraphQAConfig(maxHops = 7, useRanking = false, maxPaths = 19)
    tuned.withMaxEntities(23) shouldBe GraphQAConfig(maxHops = 7, useRanking = false, maxPaths = 19, maxEntities = 23)
  }

  "The constructor and copy" should "stay private" in {
    assertDoesNotCompile(
      "new GraphQAConfig(3, 50, 100, true, RankingAlgorithm.PageRank, true, 0.2, 5, 8, 10, 10, 500, None, 20, 20)"
    )
    assertDoesNotCompile("GraphQAConfig().copy(maxHops = 1)")
  }
}
