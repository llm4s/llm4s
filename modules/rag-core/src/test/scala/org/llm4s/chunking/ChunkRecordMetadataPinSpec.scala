package org.llm4s.chunking

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * Pins the chunk metadata `RAG` stores in each record (#3010): written against the chunkers before merged chunks
 * carried every section's headings and before offsets were set, so what a stored record holds for a chunk of one
 * section only gains the offset keys.
 */
class ChunkRecordMetadataPinSpec extends AnyFlatSpec with Matchers {

  private val offsetKeys = Set(ChunkMetadata.StartOffsetKey, ChunkMetadata.EndOffsetKey)

  private def stored(chunks: Seq[DocumentChunk]): Seq[Map[String, String]] =
    chunks.map(c => ChunkMetadata.toRecordMetadata(c.metadata).filter { case (k, _) => !offsetKeys.contains(k) })

  "a Markdown chunk of one section" should "store the same record metadata keys and values" in {
    val text =
      """# Guide
        |
        |Intro text for the guide.
        |
        |## Install
        |
        |```sh
        |sbt compile
        |```
        |
        |## Usage
        |
        |Run it.""".stripMargin
    val chunks =
      MarkdownChunker().chunk(text, ChunkingConfig(targetSize = 30, maxSize = 60, overlap = 0, minChunkSize = 0))

    chunks.map(_.content) shouldBe Seq(
      "# Guide\n\nIntro text for the guide.",
      "## Install",
      "```sh\nsbt compile\n```",
      "## Usage\n\nRun it."
    )
    stored(chunks) shouldBe Seq(
      Map("chunk.heading.0" -> "Guide"),
      Map("chunk.heading.0" -> "Guide", "chunk.heading.1" -> "Install"),
      Map(
        "chunk.heading.0"   -> "Guide",
        "chunk.heading.1"   -> "Install",
        "chunk.isCodeBlock" -> "true",
        "chunk.language"    -> "sh"
      ),
      Map("chunk.heading.0" -> "Guide", "chunk.heading.1" -> "Usage")
    )
  }

  "a sentence chunk" should "store no record metadata but its offsets" in {
    val chunks = SentenceChunker().chunk(
      "One sentence here. Another one there.",
      ChunkingConfig(targetSize = 20, maxSize = 40, overlap = 0, minChunkSize = 0)
    )
    chunks.map(_.content) shouldBe Seq("One sentence here.", "Another one there.")
    stored(chunks) shouldBe Seq(Map.empty, Map.empty)
  }

  "a simple chunk" should "store no record metadata but its offsets" in {
    stored(SimpleChunker().chunk("abcdefghij", ChunkingConfig(targetSize = 5, maxSize = 5, overlap = 0))) shouldBe
      Seq(Map.empty, Map.empty)
  }
}
