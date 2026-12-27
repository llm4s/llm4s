package org.llm4s.chunking

import org.llm4s.llmconnect.EmbeddingClient
import org.llm4s.llmconnect.config.EmbeddingModelConfig
import org.llm4s.llmconnect.model.{ EmbeddingRequest, EmbeddingResponse }
import org.llm4s.llmconnect.provider.EmbeddingProvider
import org.llm4s.model.ModelRegistryService
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * #3010's leftovers: every chunker sets `startOffset`/`endOffset`, the Markdown chunker honours `overlap` and
 * `minChunkSize`, and a merged Markdown chunk carries every section's headings.
 */
class ChunkOffsetsAndOverlapSpec extends AnyFlatSpec with Matchers {

  private given ModelRegistryService = org.llm4s.model.ModelRegistryTestSupport.defaultService()

  private def words(s: String): Seq[String] = s.split("""\s+""").toSeq.filter(_.nonEmpty)

  private def span(text: String, c: DocumentChunk): String =
    text.substring(c.metadata.startOffset.get, c.metadata.endOffset.get)

  private val prose =
    (1 to 40).map(i => s"Sentence number $i talks about topic ${i % 7}.").mkString(" ") +
      "\n\nA second paragraph follows here.  It has   odd   spacing.\n"

  private val markdown =
    """Preamble before any heading.
      |
      |# Guide
      |
      |Intro text for the guide, long enough to matter a little.
      |
      |## Install
      |
      |Install it with sbt. Then check it runs. More install words here to fill the section out.
      |
      |```sh
      |sbt compile
      |```
      |
      |## Usage
      |
      |Run it. Then read the output carefully, line by line, until it makes sense to you.
      |
      |- one item
      |- two items
      |
      |## FAQ
      |
      |Short.""".stripMargin

  private val configs = Seq(
    ChunkingConfig(targetSize = 60, maxSize = 120, overlap = 0, minChunkSize = 0),
    ChunkingConfig(targetSize = 60, maxSize = 120, overlap = 20, minChunkSize = 0),
    ChunkingConfig(targetSize = 80, maxSize = 160, overlap = 30, minChunkSize = 50),
    ChunkingConfig(targetSize = 20, maxSize = 30, overlap = 5, minChunkSize = 10)
  )

  private def checkSpans(text: String, chunks: Seq[DocumentChunk]): Unit = {
    chunks should not be empty
    chunks.foreach { c =>
      val start = c.metadata.startOffset.getOrElse(fail(s"no startOffset on $c"))
      val end   = c.metadata.endOffset.getOrElse(fail(s"no endOffset on $c"))
      start should be >= 0
      end should be <= text.length
      start should be < end
    }
    chunks.map(_.metadata.startOffset.get) shouldBe sorted
    chunks.map(_.metadata.endOffset.get) shouldBe sorted
  }

  "SimpleChunker" should "set the span each chunk is a slice of" in {
    configs.foreach { config =>
      val chunks = SimpleChunker().chunk(prose, config)
      checkSpans(prose, chunks)
      chunks.foreach(c => span(prose, c) shouldBe c.content)
    }
  }

  "SentenceChunker" should "set the span each chunk holds, its overlap included" in {
    configs.foreach { config =>
      val chunks = SentenceChunker().chunk(prose, config)
      checkSpans(prose, chunks)
      // the same words as its span: whitespace inside a force-split sentence is made one space
      chunks.foreach(c => words(span(prose, c)) shouldBe words(c.content))
      if (config.overlap == 0 && config.maxSize >= 120)
        chunks.foreach(c => span(prose, c) shouldBe c.content)
    }
  }

  it should "start a chunk's span at its overlap" in {
    val text = "Alpha beta gamma delta. Epsilon zeta eta theta. Iota kappa lambda mu."
    val chunks =
      SentenceChunker().chunk(text, ChunkingConfig(targetSize = 24, maxSize = 48, overlap = 12, minChunkSize = 0))
    chunks.map(_.content) shouldBe Seq(
      "Alpha beta gamma delta.",
      "gamma delta. Epsilon zeta eta theta.",
      "eta theta. Iota kappa lambda mu."
    )
    chunks.map(span(text, _)) shouldBe chunks.map(_.content)
  }

  /** Splits between some sentences and not others. */
  private def semanticChunker: SemanticChunker = {
    val client = EmbeddingClient(new EmbeddingProvider {
      override def embed(request: EmbeddingRequest): Result[EmbeddingResponse] =
        Right(EmbeddingResponse(embeddings = request.input.map(t => Seq(1.0, (t.hashCode % 3).toDouble))))
    })
    SemanticChunker(client, EmbeddingModelConfig(ModelName("mock-model"), 2))
  }

  "SemanticChunker" should "set the span each chunk holds" in {
    configs.foreach { config =>
      val chunks = semanticChunker.chunk(prose, config)
      checkSpans(prose, chunks)
      // the same words as its span: whitespace inside a force-split sentence is made one space
      chunks.foreach(c => words(span(prose, c)) shouldBe words(c.content))
      if (config.maxSize >= 120)
        chunks.foreach(c => span(prose, c) shouldBe c.content)
    }
    val one = semanticChunker.chunk("  One sentence only.  ", ChunkingConfig.default)
    one.map(span("  One sentence only.  ", _)) shouldBe Seq("One sentence only.")
  }

  it should "keep the whitespace between sentences as written" in {
    val config = ChunkingConfig(targetSize = 200, maxSize = 400, overlap = 0, minChunkSize = 200)
    Seq(
      "First paragraph. Still the first.\n\nSecond paragraph.\n\n- An item.\n- Another item.",
      "\u4eca\u65e5\u306f\u6674\u308c\u3067\u3059\u3002\u660e\u65e5\u306f\u96e8\u3067\u3059\u3002\u5098\u304c\u5fc5\u8981\u3067\u3059\u3002"
    ).foreach(text => semanticChunker.chunk(text, config).map(_.content) shouldBe Seq(text))
  }

  "MarkdownChunker" should "set the span each chunk was cut from" in {
    configs.foreach { config =>
      val chunks = MarkdownChunker().chunk(markdown, config)
      checkSpans(markdown, chunks)
      chunks.foreach { c =>
        // prose is its span as written; a code block's span is the fenced block in the input
        if (!c.metadata.isCodeBlock) span(markdown, c) shouldBe c.content
        else
          words(span(markdown, c)).filterNot(_.startsWith("```")) shouldBe
            words(c.content).filterNot(_.startsWith("```"))
      }
    }
  }

  it should "keep every chunk, its overlap included, within maxSize" in {
    configs.foreach { config =>
      MarkdownChunker().chunk(markdown, config).foreach(_.content.length should be <= config.maxSize)
    }
  }

  it should "start each prose chunk with the end of the one before, from a word, within overlap" in {
    val config = ChunkingConfig(targetSize = 60, maxSize = 120, overlap = 20, minChunkSize = 0)
    val plain  = MarkdownChunker().chunk(markdown, config.copy(overlap = 0)).map(_.content)
    val chunks = MarkdownChunker().chunk(markdown, config)
    chunks.size shouldBe plain.size
    val overlapped = chunks.zip(plain).zipWithIndex.collect {
      case ((c, p), i) if c.content != p =>
        c.content should endWith(p)
        val added = c.content.dropRight(p.length)
        added.length should be <= config.overlap
        val before = chunks(i - 1).content
        before.contains(added.trim) shouldBe true
        // starts at a word: the character before it in the input is whitespace
        markdown.charAt(c.metadata.startOffset.get - 1).isWhitespace shouldBe true
        c.metadata.isCodeBlock shouldBe false
        chunks(i - 1).metadata.isCodeBlock shouldBe false
        i
    }
    overlapped should not be empty
  }

  it should "add no overlap when overlap is 0" in {
    val chunks = MarkdownChunker().chunk(markdown, configs.head)
    chunks.sliding(2).foreach {
      case Seq(a, b) => b.metadata.startOffset.get should be >= a.metadata.endOffset.get
      case _         => ()
    }
  }

  it should "put a heading under minChunkSize into the code block after it" in {
    val text   = "## Install\n\n```sh\nsbt compile\n```"
    val config = ChunkingConfig(targetSize = 20, maxSize = 60, overlap = 0, minChunkSize = 15)
    val chunks = MarkdownChunker().chunk(text, config)
    chunks.map(_.content) shouldBe Seq("## Install\n\n```sh\nsbt compile\n```")
    chunks.head.metadata.isCodeBlock shouldBe true
    chunks.head.metadata.language shouldBe Some("sh")
    chunks.head.metadata.headings shouldBe Seq("Install")
    MarkdownChunker().chunk(text, config.copy(minChunkSize = 0)).map(_.content) shouldBe
      Seq("## Install", "```sh\nsbt compile\n```")
  }

  it should "merge a chunk under minChunkSize with the next section, within maxSize" in {
    val text   = "# A\n\nOne.\n\n# B\n\nTwo two two two two two.\n\n# C\n\nThree three three three three."
    val small  = ChunkingConfig(targetSize = 20, maxSize = 40, overlap = 0, minChunkSize = 0)
    val merged = small.copy(minChunkSize = 15)
    MarkdownChunker().chunk(text, small).map(_.content) shouldBe
      Seq("# A\n\nOne.", "# B\n\nTwo two two two two two.", "# C\n\nThree three three three three.")
    val chunks = MarkdownChunker().chunk(text, merged)
    chunks.map(_.content) shouldBe
      Seq("# A\n\nOne.\n\n# B\n\nTwo two two two two two.", "# C\n\nThree three three three three.")
    chunks.foreach(_.content.length should be <= merged.maxSize)
  }

  it should "merge a last chunk under minChunkSize into the one before" in {
    val text   = "# A\n\nSome words in section A.\n\n# B\n\nEnd."
    val config = ChunkingConfig(targetSize = 20, maxSize = 60, overlap = 0, minChunkSize = 12)
    MarkdownChunker().chunk(text, config).map(_.content) shouldBe Seq(text)
    MarkdownChunker().chunk(text, config.copy(minChunkSize = 0)).map(_.content) shouldBe
      Seq("# A\n\nSome words in section A.", "# B\n\nEnd.")
  }

  it should "carry the headings of every section a merged chunk holds" in {
    val text   = "# Guide\n\n## Install\n\nGet it.\n\n## Usage\n\nRun it."
    val chunks = MarkdownChunker().chunk(text, ChunkingConfig(targetSize = 200, maxSize = 300, overlap = 0))
    chunks.map(_.content) shouldBe Seq(text)
    val meta = chunks.head.metadata
    meta.headings shouldBe Seq("Guide")
    meta.sectionHeadings shouldBe Seq(Seq("Guide"), Seq("Guide", "Install"), Seq("Guide", "Usage"))
    meta.allHeadings shouldBe meta.sectionHeadings
    ChunkMetadata.fromRecordMetadata(ChunkMetadata.toRecordMetadata(meta)) shouldBe meta
    ChunkMetadata.toRecordMetadata(meta).filter(_._1.startsWith("chunk.section.")) shouldBe Map(
      "chunk.section.0.heading.0" -> "Guide",
      "chunk.section.1.heading.0" -> "Guide",
      "chunk.section.1.heading.1" -> "Install",
      "chunk.section.2.heading.0" -> "Guide",
      "chunk.section.2.heading.1" -> "Usage"
    )
  }

  it should "carry the hierarchy of the section its overlap comes from" in {
    val text   = "# A\n\nAlpha words run on here.\n\n# B\n\nBeta words run on here."
    val config = ChunkingConfig(targetSize = 30, maxSize = 60, overlap = 10, minChunkSize = 0)
    val chunks = MarkdownChunker().chunk(text, config)
    chunks.map(_.content) shouldBe Seq("# A\n\nAlpha words run on here.", "on here.\n\n# B\n\nBeta words run on here.")
    val b = chunks(1).metadata
    span(text, chunks(1)) shouldBe chunks(1).content
    b.headings shouldBe Seq.empty
    b.sectionHeadings shouldBe Seq(Seq("A"), Seq("B"))
    b.allHeadings shouldBe Seq(Seq("A"), Seq("B"))
    ChunkMetadata.toRecordMetadata(b).filter { case (k, _) => k.startsWith("chunk.") && !k.contains("Offset") } shouldBe
      Map("chunk.section.0.heading.0" -> "A", "chunk.section.1.heading.0" -> "B")
    // no overlap: only its own section's
    MarkdownChunker().chunk(text, config.copy(overlap = 0))(1).metadata.allHeadings shouldBe Seq(Seq("B"))
  }

  it should "add no hierarchy for text under no heading" in {
    val chunks =
      MarkdownChunker().chunk("Preamble.\n\n# Only\n\nBody.", ChunkingConfig(targetSize = 200, maxSize = 300))
    chunks.map(_.metadata.headings) shouldBe Seq(Seq("Only"))
    chunks.map(_.metadata.sectionHeadings) shouldBe Seq(Seq.empty)
  }

  "ChunkMetadata.withSectionHeadings" should "keep one hierarchy in headings alone, and several as their common one" in {
    ChunkMetadata.empty.withSectionHeadings(Seq.empty) shouldBe ChunkMetadata.empty
    ChunkMetadata.empty.withSectionHeadings(Seq(Seq("A", "B"), Seq("A", "B"))) shouldBe
      ChunkMetadata(headings = Seq("A", "B"))
    val two = ChunkMetadata.empty.withSectionHeadings(Seq(Seq("A", "B"), Seq("C")))
    two.headings shouldBe Seq.empty
    two.sectionHeadings shouldBe Seq(Seq("A", "B"), Seq("C"))
    ChunkMetadata(headings = Seq("X")).allHeadings shouldBe Seq(Seq("X"))
    ChunkMetadata.empty.allHeadings shouldBe Seq.empty
  }

  "ChunkMetadata.fromRecordMetadata" should "read a record written before section headings as one hierarchy" in {
    val meta = ChunkMetadata.fromRecordMetadata(Map("chunk.heading.0" -> "Guide", "chunk.heading.1" -> "Usage"))
    meta shouldBe ChunkMetadata(headings = Seq("Guide", "Usage"))
    meta.allHeadings shouldBe Seq(Seq("Guide", "Usage"))
  }

  "ForceSplit.parts" should "give each part the span it was cut from" in {
    val text = "one  two\tthree\n\nfour " + ("x" * 25) + " five"
    Seq(false, true).foreach { byLine =>
      val parts = ForceSplit.parts(text, 10, byLine)
      parts.foreach { p =>
        p.text.length should be <= 10
        words(text.substring(p.start, p.end)) shouldBe words(p.text)
      }
      parts.map(_.text) shouldBe ForceSplit(text, 10, byLine)
    }
  }
}
