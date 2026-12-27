---
layout: page
title: Document Chunking
description: "Split documents into chunks for LLM4S embeddings: chunking strategies, presets, source and chunk metadata, validated settings and best practices."
search_title: "Document chunking for RAG in Scala"
nav_order: 9
parent: Vector Store
grand_parent: RAG and Data
type: guide
module: llm4s-rag
---

# Document Chunking
{: .no_toc }

Split documents into chunks before they are embedded and stored.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

Document chunking splits text into manageable pieces for embedding and retrieval. LLM4S provides multiple chunking strategies optimized for different content types. In the examples, `documentText` is the text to split.

## Quick Start

```scala
import org.llm4s.chunking._

// Create a sentence-aware chunker (recommended)
val chunker = ChunkerFactory.sentence()

// Chunk a document
val chunks = chunker.chunk(documentText, ChunkingConfig(
  targetSize = 800,   // Target chunk size in characters
  maxSize = 1200,     // Longer sentences are split at whitespace, a longer word is cut; overlap counts inside it
  overlap = 150       // Overlap between consecutive chunks
))

chunks.foreach { chunk =>
  println(s"[${chunk.index}] ${chunk.content.take(50)}...")
}
```

## Chunking Strategies

```scala
import org.llm4s.chunking._

// Sentence-aware chunking (recommended for most text)
// Respects sentence boundaries for semantic coherence
val sentenceChunker = ChunkerFactory.sentence()

// Simple character-based chunking
// Fast but may split mid-sentence
val simpleChunker = ChunkerFactory.simple()

// Auto-detect based on content
// Detects markdown and chooses appropriate strategy
val autoChunker = ChunkerFactory.auto(documentText)

// By strategy name
val chunker = ChunkerFactory.create("sentence")  // or "simple"
```

## Configuration Presets

```scala
import org.llm4s.chunking._

// Default: 800 char target, 150 overlap
val defaultConfig = ChunkingConfig.default

// Small chunks: 400 char target, 75 overlap
// Better for precise retrieval
val smallConfig = ChunkingConfig.small

// Large chunks: 1500 char target, 250 overlap
// Better for broader context
val largeConfig = ChunkingConfig.large

// No overlap
val noOverlapConfig = ChunkingConfig.noOverlap

// Custom configuration
val customConfig = ChunkingConfig(
  targetSize = 600,
  maxSize = 900,
  overlap = 100,
  minChunkSize = 50,
  preserveCodeBlocks = true,
  preserveHeadings = true
)
```

## With Source Metadata

```scala
import org.llm4s.chunking._

val chunker = ChunkerFactory.sentence()

// Chunks include source file in metadata
val chunks = chunker.chunkWithSource(
  text = documentText,
  sourceFile = "docs/guide.md",
  config = ChunkingConfig.default
)

chunks.foreach { chunk =>
  println(s"From: ${chunk.metadata.sourceFile.getOrElse("unknown")}")
  println(s"Content: ${chunk.content.take(50)}...")
}
```

## Chunk Metadata

Every chunker sets `startOffset` and `endOffset` on a chunk's `metadata`: the chunk was cut from
`text.substring(startOffset, endOffset)` of the text it was given, its overlap included. Where a chunker keeps the
text as written (the simple chunker, sentences joined in the sentence chunker, Markdown prose) the content is that
span; where it does not (a long sentence split at whitespace, a Markdown code block fenced again) the span is still
where it came from.

The Markdown chunker records the heading hierarchy in `headings`. A chunk that holds sections under different headings
has their common hierarchy in `headings` and each section's in `sectionHeadings`; `allHeadings` reads either:

```scala
import org.llm4s.chunking._

val markdownText = "# Guide\n\n## Install\n\nGet it.\n\n## Usage\n\nRun it."
val merged = ChunkerFactory.markdown().chunk(markdownText, ChunkingConfig.default).head.metadata

merged.headings        // Seq("Guide")
merged.allHeadings     // Seq(Seq("Guide"), Seq("Guide", "Install"), Seq("Guide", "Usage"))
merged.startOffset     // Some(0)
```

The Markdown chunker honours `overlap` (a chunk starts with the end of the prose chunk before it, from a word, within
`overlap` and `maxSize`; never into or out of a code block) and `minChunkSize` (a chunk under it takes the next section
while both fit in `maxSize`, so a lone heading goes in with the code block after it).

The simple chunker starts each chunk `targetSize - overlap` characters after the one before, and the chunk that
reaches the end of the text is the last, so a text no longer than `targetSize` is one chunk.

## Invalid Chunking Settings

`ChunkingConfig` checks its values when you build it, so a chunker never receives a configuration it cannot handle:

| Rule | Failing example |
|------|-----------------|
| `targetSize` is positive | `ChunkingConfig(targetSize = 0)` |
| `maxSize >= targetSize` | `ChunkingConfig(targetSize = 800, maxSize = 400)` |
| `0 <= overlap < targetSize` | `ChunkingConfig(targetSize = 800, overlap = 800)` |
| `minChunkSize` is not negative | `ChunkingConfig(minChunkSize = -1)` |

A value that breaks a rule throws `IllegalArgumentException` (the message names the rule, for example
`overlap must be >= 0 and < targetSize`). `RAGConfig.withChunking(strategy, size, overlap)` builds a
`ChunkingConfig`, so it throws too. Every configuration that *can* be built is safe: no chunker throws for it, and the
largest overlap allowed (`targetSize - 1`) still moves each chunk one character forward.

When the sizes come from user input, check them first. To get a `Left(ValidationError)` straight from the numbers, use
`ChunkingUtils.chunkTextValidated`; to build a config, let the constructor decide:

```scala
import org.llm4s.chunking.ChunkingConfig
import org.llm4s.llmconnect.utils.ChunkingUtils
import org.llm4s.syntax.toResult
import org.llm4s.types.Result
import scala.util.Try

val text = "one two three four five six seven eight nine ten"

// Left(ValidationError) with field "overlap" (or "size"), not an exception
val chunks = ChunkingUtils.chunkTextValidated(text, size = 20, overlap = 20)

def chunkingConfig(size: Int, overlap: Int): Result[ChunkingConfig] =
  Try(
    ChunkingConfig(
      targetSize = size,
      maxSize = math.min(size.toLong * 3 / 2, Int.MaxValue.toLong).toInt, // Long: no overflow for a large size
      overlap = overlap
    )
  ).toResult
```

## Chunking Best Practices

| Content Type | Recommended Strategy | Config |
|--------------|---------------------|--------|
| Prose/articles | `sentence` | `default` |
| Technical docs | `sentence` | `large` |
| Code files | `simple` | Custom with no overlap |
| Q&A pairs | `sentence` | `small` |
| Mixed content | `auto` | `default` |

**Tips:**
- Use overlap for context continuity in retrieval
- Smaller chunks improve retrieval precision but may lose context
- Larger chunks preserve context but may dilute relevance
- Sentence chunking prevents mid-thought splits
