package org.llm4s.knowledgegraph.graphrag

import org.llm4s.error.ValidationError
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

class GraphRAGConfigSpec extends AnyFunSuite with Matchers with org.scalatest.EitherValues {

  private def failedField(config: GraphRAGConfig): String =
    config.validate.left.value match {
      case v: ValidationError => v.field
      case other              => fail(s"expected a ValidationError, got $other")
    }

  test("the defaults are valid") {
    val config = GraphRAGConfig()
    (
      config.maxCommunityLevels,
      config.communityIterations,
      config.minCommunitySize,
      config.globalTopCommunities,
      config.localTraversalDepth,
      config.hybridVectorWeight,
      config.hybridGraphWeight,
      config.routeToHybrid
    ) shouldBe ((3, 8, 2, 4, 2, 0.6, 0.4, false))
    config.validate shouldBe Right(config)
  }

  private val integerFields: List[(String, Int => GraphRAGConfig)] = List(
    "maxCommunityLevels"   -> (v => GraphRAGConfig(maxCommunityLevels = v)),
    "communityIterations"  -> (v => GraphRAGConfig(communityIterations = v)),
    "minCommunitySize"     -> (v => GraphRAGConfig(minCommunitySize = v)),
    "globalTopCommunities" -> (v => GraphRAGConfig(globalTopCommunities = v)),
    "localTraversalDepth"  -> (v => GraphRAGConfig(localTraversalDepth = v))
  )

  integerFields.foreach { case (field, build) =>
    test(s"$field below 1 is refused and names the field, 1 is accepted") {
      failedField(build(0)) shouldBe field
      build(1).validate.isRight shouldBe true
    }
  }

  private val weightFields: List[(String, Double => GraphRAGConfig)] = List(
    "hybridVectorWeight" -> (v => GraphRAGConfig(hybridVectorWeight = v)),
    "hybridGraphWeight"  -> (v => GraphRAGConfig(hybridGraphWeight = v))
  )

  weightFields.foreach { case (field, build) =>
    List(-0.1, Double.NaN, Double.PositiveInfinity, Double.NegativeInfinity).foreach { bad =>
      test(s"$field = $bad is refused and names the field") {
        failedField(build(bad)) shouldBe field
        GraphRAGConfig
          .create(
            hybridVectorWeight = if (field == "hybridVectorWeight") bad else 0.6,
            hybridGraphWeight = if (field == "hybridGraphWeight") bad else 0.4
          )
          .isLeft shouldBe true
      }
    }
  }

  test("one weight may be 0, both 0 is refused") {
    GraphRAGConfig(hybridVectorWeight = 0.0).validate.isRight shouldBe true
    GraphRAGConfig(hybridGraphWeight = 0.0).validate.isRight shouldBe true
    failedField(GraphRAGConfig(hybridVectorWeight = 0.0, hybridGraphWeight = 0.0)) shouldBe "hybridGraphWeight"
  }

  test("create is a Left for an infinite hybrid weight") {
    GraphRAGConfig.create(hybridVectorWeight = Double.PositiveInfinity).isLeft shouldBe true
  }

  test("every setter changes only its own field") {
    val base = GraphRAGConfig()
    base.withMaxCommunityLevels(9) shouldBe GraphRAGConfig(maxCommunityLevels = 9)
    base.withCommunityIterations(9) shouldBe GraphRAGConfig(communityIterations = 9)
    base.withMinCommunitySize(9) shouldBe GraphRAGConfig(minCommunitySize = 9)
    base.withGlobalTopCommunities(9) shouldBe GraphRAGConfig(globalTopCommunities = 9)
    base.withLocalTraversalDepth(9) shouldBe GraphRAGConfig(localTraversalDepth = 9)
    base.withHybridVectorWeight(0.9) shouldBe GraphRAGConfig(hybridVectorWeight = 0.9)
    base.withHybridGraphWeight(0.9) shouldBe GraphRAGConfig(hybridGraphWeight = 0.9)
    base.withRouteToHybrid(true) shouldBe GraphRAGConfig(routeToHybrid = true)
  }
}
