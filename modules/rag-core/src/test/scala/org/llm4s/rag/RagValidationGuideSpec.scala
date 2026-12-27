package org.llm4s.rag

import org.llm4s.testutil.GuideMirror

import org.llm4s.chunking.{ ChunkerFactory, ChunkingConfig }
import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.utils.ChunkingUtils
import org.llm4s.syntax.toResult
import org.llm4s.types.Result
import org.llm4s.vectorstore._
import org.scalatest.EitherValues
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import scala.util.Try

/**
 * The snippets of the "Weighted score fusion" part of `docs/guide/hybrid-search.md` and the "Invalid chunking settings"
 * part of `docs/guide/document-chunking.md` (both once in `docs/guide/vector-store.md`), compiled and run as written (#1318, items 4 to 6).
 *
 * If a snippet here stops compiling or an assertion fails, the guide is teaching something that no longer works:
 * change the guide and this spec together. Each `snippet` method is the code of one block in the guide; the
 * assertions pin what the surrounding prose claims.
 */
@org.llm4s.tags.DocsSpec
class RagValidationGuideSpec extends AnyWordSpec with Matchers with EitherValues {

  // ---- Weighted score fusion: how the two channels are combined

  private def snippetWeakestHit(): Result[Seq[(String, Double)]] = {
    // Only the vector channel counts (vector weight 1.0), and the keyword channel finds nothing.
    // guide-block
    val hits = for {
      store    <- VectorStoreFactory.inMemory()
      keywords <- KeywordIndex.inMemory()
      _        <- store.upsert(VectorRecord("strong", Array(1f, 0f), Some("strong")))
      _        <- store.upsert(VectorRecord("weak", Array(0.6f, 0.8f), Some("weak")))
      found <- HybridSearcher(store, keywords).search(
        Array(1f, 0f),
        "no keyword matches this",
        topK = 5,
        strategy = FusionStrategy.WeightedScore(vectorWeight = 1.0, keywordWeight = 0.0)
      )
    } yield found.map(hit => hit.id -> hit.score)
    // end-guide-block
    hits
  }

  "WeightedScore fusion" should {
    "keep vector scores on their shared (1 + cos) / 2 scale (#3006)" in {
      val scores = snippetWeakestHit().value.toMap
      scores("strong") shouldBe 1.0 +- 1e-6
      // cosine 0.6; a chunk the channel missed would score 0.0
      scores("weak") shouldBe 0.8 +- 1e-6
    }

    "return the best hit first" in {
      snippetWeakestHit().value.map(_._1) shouldBe Seq("strong", "weak")
    }
  }

  // ---- Weighted score fusion: invalid weights

  private def weightedScore(vector: Double, keyword: Double): Result[FusionStrategy] =
    Try(FusionStrategy.WeightedScore(vector, keyword)).toResult

  "an invalid WeightedScore" should {
    "throw IllegalArgumentException from the constructor, and from RAGConfig.withWeightedScore" in {
      an[IllegalArgumentException] should be thrownBy FusionStrategy.WeightedScore(0.0, 0.0)
      an[IllegalArgumentException] should be thrownBy FusionStrategy.WeightedScore(-0.1, 1.0)
      an[IllegalArgumentException] should be thrownBy FusionStrategy.WeightedScore(Double.NaN, 1.0)
      an[IllegalArgumentException] should be thrownBy FusionStrategy.WeightedScore(Double.PositiveInfinity, 1.0)
      an[IllegalArgumentException] should be thrownBy RAGConfig().withWeightedScore(0.0, 0.0)
    }

    "become a Left when the weights come from user input and are checked with Try" in {
      weightedScore(0.7, 0.3).value shouldBe FusionStrategy.WeightedScore(0.7, 0.3)
      weightedScore(0.0, 0.0).left.value.message should include("At least one weight must be positive")
      weightedScore(Double.NaN, 1.0).isLeft shouldBe true
      weightedScore(Double.PositiveInfinity, 1.0).isLeft shouldBe true
      weightedScore(-1.0, 1.0).isLeft shouldBe true
    }
  }

  // ---- Reciprocal Rank Fusion: invalid k

  "an invalid RRF k" should {
    "throw IllegalArgumentException from the constructor, and from the withRRF builders (#4084)" in {
      val negative = the[IllegalArgumentException] thrownBy FusionStrategy.RRF(-1)
      negative.getMessage should include("RRF k must be non-negative, got: -1")
      an[IllegalArgumentException] should be thrownBy FusionStrategy.RRF(Int.MinValue)
      an[IllegalArgumentException] should be thrownBy RAGConfig.default.withRRF(-1)
      an[IllegalArgumentException] should be thrownBy HybridSearcher.Config.default.withRRF(-1)
    }

    "accept 0, which scores each hit 1 / rank" in {
      FusionStrategy.RRF(0).k shouldBe 0
      RAGConfig.default.withRRF(0).fusionStrategy shouldBe FusionStrategy.RRF(0)
    }
  }

  // ---- Invalid chunking settings

  private def chunkingConfig(size: Int, overlap: Int): Result[ChunkingConfig] =
    Try(
      ChunkingConfig(
        targetSize = size,
        maxSize = math.min(size.toLong * 3 / 2, Int.MaxValue.toLong).toInt,
        overlap = overlap
      )
    ).toResult

  "an invalid ChunkingConfig" should {
    "throw IllegalArgumentException naming the rule that failed" in {
      val overlapTooBig = the[IllegalArgumentException] thrownBy ChunkingConfig(targetSize = 800, overlap = 800)
      overlapTooBig.getMessage should include("overlap must be >= 0 and < targetSize")

      val noSize = the[IllegalArgumentException] thrownBy ChunkingConfig(targetSize = 0)
      noSize.getMessage should include("targetSize must be positive")

      val maxBelowTarget = the[IllegalArgumentException] thrownBy ChunkingConfig(targetSize = 800, maxSize = 400)
      maxBelowTarget.getMessage should include("maxSize must be >= targetSize")
    }

    "also throw from RAGConfig.withChunking(strategy, size, overlap), which builds one" in {
      an[IllegalArgumentException] should be thrownBy
        RAGConfig().withChunking(ChunkerFactory.Strategy.Simple, 100, 100)
      RAGConfig().withChunking(ChunkerFactory.Strategy.Simple, 100, 99).chunkingConfig.overlap shouldBe 99
    }

    "become a Left when the sizes come from user input and are checked with Try" in {
      chunkingConfig(800, 150).value.overlap shouldBe 150
      chunkingConfig(1000000000, 0).value.maxSize shouldBe 1500000000
      chunkingConfig(Int.MaxValue, Int.MaxValue - 1).value.maxSize shouldBe Int.MaxValue
      chunkingConfig(800, 800).left.value.message should include("overlap must be >= 0 and < targetSize")
      chunkingConfig(0, 0).left.value.message should include("targetSize must be positive")
    }

    "be reported as a Left(ValidationError) by ChunkingUtils.chunkTextValidated" in {
      // guide-block
      val text = "one two three four five six seven eight nine ten"
      // end-guide-block
      ChunkingUtils.chunkTextValidated(text, size = 20, overlap = 5).value should not be empty

      val badOverlap = ChunkingUtils.chunkTextValidated(text, size = 20, overlap = 20).left.value
      badOverlap shouldBe a[ValidationError]
      badOverlap.asInstanceOf[ValidationError].field shouldBe "overlap"

      val badSize = ChunkingUtils.chunkTextValidated(text, 0, 0).left.value
      badSize.asInstanceOf[ValidationError].field shouldBe "size"
    }
  }

  "docs/guide/hybrid-search.md and document-chunking.md" should {
    "show every block this spec runs, as written" in {
      val pages = Seq("docs/guide/hybrid-search.md", "docs/guide/document-chunking.md")
      val spec  = "modules/rag-core/src/test/scala/org/llm4s/rag/RagValidationGuideSpec.scala"
      // each block is on one of the two pages: the regions (`spec:line`) that neither page shows
      val missing = pages.map(page => GuideMirror.missingFromPage(page, spec).map(_.takeWhile(_ != ' ')).toSet)
      missing.reduce(_ intersect _) shouldBe empty
    }
  }
}
