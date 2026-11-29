package org.llm4s.chunking

import org.scalacheck.Gen
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks

/**
 * #3009 and #3010: no chunk exceeds `maxSize`, wherever an oversize section or sentence comes, Markdown headings and
 * fences follow CommonMark, and sentences split in any script.
 */
class ChunkerBoundsSpec extends AnyFlatSpec with Matchers with ScalaCheckPropertyChecks {

  implicit override val generatorDrivenConfig: PropertyCheckConfiguration =
    PropertyCheckConfiguration(minSuccessful = 100)

  private val config = ChunkingConfig(targetSize = 200, maxSize = 300, overlap = 40, minChunkSize = 50)

  private val word: Gen[String] =
    Gen
      .frequency(20 -> Gen.choose(1, 12), 1 -> Gen.choose(200, 900))
      .flatMap(n => Gen.listOfN(n, Gen.alphaChar).map(_.mkString))
  private val sentence: Gen[String] =
    Gen.choose(1, 80).flatMap(n => Gen.listOfN(n, word)).map(_.mkString(" ").capitalize + ".")
  private val text: Gen[String] = Gen.choose(1, 30).flatMap(n => Gen.listOfN(n, sentence)).map(_.mkString(" "))
  private val markdown: Gen[String] = Gen.choose(1, 8).flatMap { n =>
    Gen.listOfN(n, Gen.zip(Gen.choose(1, 3), text)).map(_.map((l, t) => s"${"#" * l} Heading\n\n$t").mkString("\n\n"))
  }

  "SentenceChunker" should "never emit a chunk over maxSize" in {
    forAll(text)(t => SentenceChunker().chunk(t, config).foreach(_.content.length should be <= config.maxSize))
  }

  "MarkdownChunker" should "never emit a chunk over maxSize, an oversize section after a short one included" in {
    val big = "word " * 4000
    MarkdownChunker()
      .chunk(s"# Intro\n\nshort\n\n## Big\n\n$big", config)
      .foreach(
        _.content.length should be <= config.maxSize
      )
    forAll(markdown)(t => MarkdownChunker().chunk(t, config).foreach(_.content.length should be <= config.maxSize))
  }

  it should "record sibling headings as siblings, whatever level comes first" in {
    val chunks = MarkdownChunker().chunk(
      "## Install\n\nsteps\n\n## Usage\n\nuse\n\n## API\n\napi",
      ChunkingConfig(targetSize = 10, maxSize = 20, overlap = 0, minChunkSize = 0)
    )
    chunks.map(_.metadata.headings).filter(_.nonEmpty).distinct shouldBe Seq(Seq("Install"), Seq("Usage"), Seq("API"))
  }

  it should "read a tilde and an indented fence as code, so a # comment inside is no heading" in {
    val md     = "# Title\n\n  ~~~python\n  # not a heading\n  x = 1\n  ~~~\n\nafter"
    val chunks = MarkdownChunker().chunk(md, ChunkingConfig(targetSize = 500, maxSize = 600, overlap = 0))
    chunks.flatMap(_.metadata.headings).distinct shouldBe Seq("Title")
    chunks.exists(_.metadata.isCodeBlock) shouldBe true
  }

  it should "fence every part of a code block it splits" in {
    val code = (1 to 200).map(i => s"val x$i = $i").mkString("\n")
    val parts =
      MarkdownChunker().chunk(s"```scala\n$code\n```", ChunkingConfig(targetSize = 200, maxSize = 300, overlap = 0))
    parts.size should be > 1
    parts.foreach { p =>
      p.content should startWith("```scala")
      p.content should endWith("```")
      p.content.length should be <= 300
    }
  }

  it should "keep a split code block within a maxSize smaller than its fences, whatever the language tag" in {
    val cases = for {
      maxSize <- Gen.choose(2, 40)
      lang    <- Gen.choose(0, 30).flatMap(n => Gen.listOfN(n, Gen.alphaLowerChar).map(_.mkString))
      code    <- Gen.choose(1, 200).flatMap(n => Gen.listOfN(n, Gen.oneOf('x', ' ', '\n')).map(_.mkString))
    } yield (maxSize, lang, code)
    forAll(cases) { case (maxSize, lang, code) =>
      whenever(code.trim.nonEmpty) {
        val cfg = ChunkingConfig(targetSize = 1, maxSize = maxSize, overlap = 0, minChunkSize = 0)
        MarkdownChunker()
          .chunk(s"```$lang\n$code\n```", cfg)
          .foreach(c => withClue(c.content)(c.content.length should be <= maxSize))
      }
    }
    MarkdownChunker()
      .chunk("```scala\nx\n```", ChunkingConfig(targetSize = 5, maxSize = 10, overlap = 0, minChunkSize = 0))
      .map(_.content) shouldBe Seq("```\nx\n```")
  }

  "SemanticChunker's splitter" should "split CJK text and sentences starting with a non-ASCII capital or a digit" in {
    val split = SentenceChunker().splitIntoSentences("这是第一句。这是第二句！Était-ce vrai? Ölgemälde sind teuer. 3 cats ran.")
    split.map(_.text) shouldBe Seq("这是第一句。", "这是第二句！", "Était-ce vrai?", "Ölgemälde sind teuer.", "3 cats ran.")
  }

  it should "end a sentence at no., co., st. and ed., but keep No. before a number" in {
    SentenceChunker().splitIntoSentences("I said no. Then I left. See No. 5 for more.").map(_.text) shouldBe
      Seq("I said no.", "Then I left.", "See No. 5 for more.")
  }

  "ForceSplit" should "cut a word longer than the limit, never inside a surrogate pair" in {
    val emoji = "😀" * 10
    val parts = ForceSplit(emoji, 5)
    parts.mkString shouldBe emoji
    parts.foreach { p =>
      p.length should be <= 5
      Character.isLowSurrogate(p.head) shouldBe false
    }
  }
}
