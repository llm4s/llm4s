package org.llm4s.chunking

import scala.util.matching.Regex

/**
 * Markdown-aware document chunker.
 *
 * Preserves markdown structure by:
 * - Respecting heading boundaries (# through ######)
 * - Keeping code blocks intact when possible
 * - Tracking heading hierarchy in chunk metadata
 * - Preserving list structure
 *
 * This chunker produces higher quality chunks for markdown content
 * because it understands document structure.
 *
 * Usage:
 * {{{
 * val chunker = MarkdownChunker()
 * val chunks = chunker.chunk(markdownText, ChunkingConfig(targetSize = 800))
 *
 * chunks.foreach { c =>
 *   val headingPath = c.metadata.headings.mkString(" > ")
 *   println(s"[$$headingPath] $${c.content.take(50)}...")
 * }
 * }}}
 */
class MarkdownChunker extends DocumentChunker {

  // A heading as CommonMark 4.2 has it (#4257): up to three spaces of indent, then one to six #s and its text. The
  // text starts at a non-whitespace character, so the spaces before it can end in one place only: with `.+` a line of
  // spaces that is not a heading took quadratic time (#4275).
  private val headingPattern: Regex = """^ {0,3}(#{1,6})\s+(\S.*)$""".r

  // A fenced code block as CommonMark has it (#3010): up to three spaces of indent, then three or more backticks or
  // tildes and an optional info string; it closes on a fence of the same character, at least as long, with nothing
  // after it but spaces. A backtick fence's info string holds no backtick (CommonMark 4.5), so a line such as
  // "```npm install``` then run it." is a paragraph with inline code, not a fence (#3947). The tildes are possessive
  // (`{3,}+`), so they end in one place only: `.*` takes a tilde too, and a line of them that is not a fence took
  // quadratic time (#4302).
  private val codeBlockStart: Regex = """^ {0,3}(?:(`{3,})([^`]*)|(~{3,}+)(.*))$""".r

  // the list markers a line opens with when a fence comes right after them (#4276): `- `, `1. `, or both as `- 1. `.
  // The `++` never gives a marker back: with `+`, a long line of `- - - ` overflowed the stack.
  private val markersBeforeFence: Regex = """^ {0,3}(?:(?:[-*+]|\d{1,9}[.)]) {1,4})++(?=`{3}|~{3})""".r

  /** The columns of white space `line` starts with; a tab goes to the next multiple of four (CommonMark 2.2). */
  private def indentOf(line: String): Int =
    line.iterator
      .takeWhile(c => c == ' ' || c == '\t')
      .foldLeft(0)((column, c) => if (c == '\t') column + 4 - column % 4 else column + 1)

  override def chunk(text: String, config: ChunkingConfig): Seq[DocumentChunk] = {
    if (text.isEmpty) {
      return Seq.empty
    }

    // Parse markdown into sections
    val sections = parseMarkdownSections(text)

    // Group sections into chunks, merge one under minChunkSize, then add the overlap (#3010)
    val chunks = withOverlap(text, mergeSmallLast(groupSectionsIntoChunks(sections, config), config), config)

    // Filter empty chunks and assign indices
    chunks
      .filter(_.content.trim.nonEmpty)
      .zipWithIndex
      .map { case (chunk, idx) => chunk.toDocumentChunk(idx, config.preserveHeadings) }
  }

  /**
   * The level and text of `line`, if it is a heading. A closing sequence of #s with a space before it is not part of the
   * text: `## Install ##` is `Install`, and `# About C#` keeps its # (#4257). A line left with no text is not a heading,
   * as `##` alone is not.
   */
  private def headingOf(line: String): Option[(Int, String)] =
    headingPattern.findFirstMatchIn(line).flatMap { m =>
      val text        = m.group(2).trim
      val beforeClose = text.take(text.lastIndexWhere(_ != '#') + 1)
      val unclosed    = if (beforeClose.lastOption.forall(_.isWhitespace)) beforeClose.trim else text
      Option.when(unclosed.nonEmpty)(m.group(1).length -> unclosed)
    }

  /**
   * Parse markdown text into structural sections, each with its span of `text`.
   */
  private def parseMarkdownSections(text: String): Seq[MarkdownSection] = {
    val lines    = text.split("\n", -1)
    val sections = new scala.collection.mutable.ArrayBuffer[MarkdownSection]()

    // the open headings as (level, text): a new heading closes every open one at its level or deeper (#3010), so
    // `## Install` then `## Usage` are siblings, whatever levels came before
    var openHeadings: Seq[(Int, String)]  = Seq.empty
    def currentHeadings: Seq[String]      = openHeadings.map(_._2)
    var currentContent                    = new StringBuilder()
    var contentStart                      = 0
    var inCodeBlock                       = false
    var fence                             = ""
    var codeBlockLanguage: Option[String] = None
    var codeBlockInfo: Option[String]     = None
    var codeBlockContent                  = new StringBuilder()
    var codeStart                         = 0
    var codeContentStart                  = 0
    var codeIndent                        = 0 // of the content of the list item the block is in, 0 outside a list
    var lineStart                         = 0

    // the prose so far as a section, trimmed, with the span of `text` it holds; the builder is always a slice of
    // `text` from `contentStart`, so it starts again empty whether or not it held anything but whitespace
    def flushProse(): Unit = {
      val raw     = currentContent.toString
      val trimmed = raw.trim
      if (trimmed.nonEmpty) {
        val start = contentStart + raw.indexWhere(_ > ' ')
        sections += MarkdownSection(trimmed, currentHeadings, isCodeBlock = false, None, start, start + trimmed.length)
      }
      currentContent = new StringBuilder()
    }
    def appendProse(line: String): Unit = {
      if (currentContent.isEmpty) contentStart = lineStart
      else currentContent.append("\n")
      currentContent.append(line)
    }

    // the code block so far as a section: its span runs from the opening fence to `end`
    def endCodeBlock(end: Int): Unit = {
      sections += MarkdownSection(
        content = codeBlockContent.toString,
        headings = currentHeadings,
        isCodeBlock = true,
        language = codeBlockLanguage,
        start = codeStart,
        end = end,
        contentStart = if (codeBlockContent.isEmpty) lineStart else codeContentStart,
        info = codeBlockInfo
      )
      codeBlockContent = new StringBuilder()
      inCodeBlock = false
      codeBlockLanguage = None
      codeBlockInfo = None
    }
    // a block with no closing fence; one that holds nothing is dropped
    def endUnclosedCodeBlock(): Unit =
      if (codeBlockContent.toString.trim.nonEmpty) endCodeBlock(codeContentStart + codeBlockContent.length)
      else {
        codeBlockContent = new StringBuilder()
        inCodeBlock = false
      }

    for (line <- lines) {
      // a line to the left of the list item's content ends the item, and the block in it with it (CommonMark 4.5)
      if (inCodeBlock && line.trim.nonEmpty && indentOf(line) < codeIndent) endUnclosedCodeBlock()
      if (inCodeBlock) {
        // Check for code block end: the opening fence's character, at least as many, nothing after but spaces
        val trimmed = line.dropWhile(_ == ' ')
        val closes =
          line.length - trimmed.length - codeIndent <= 3 && trimmed.trim.nonEmpty &&
            trimmed.trim.forall(_ == fence.head) && trimmed.trim.length >= fence.length
        if (closes) endCodeBlock(lineStart + line.length)
        else {
          if (codeBlockContent.nonEmpty) codeBlockContent.append("\n")
          else codeContentStart = lineStart
          codeBlockContent.append(line)
        }
      } else {
        // Check for code block start, at the start of the line or after its list markers
        val markers = markersBeforeFence.findPrefixOf(line).getOrElse("")
        codeBlockStart.findFirstMatchIn(line.substring(markers.length)) match {
          case Some(m) =>
            // Save any accumulated content before code block, the list markers included
            if (markers.nonEmpty) appendProse(markers)
            flushProse()
            inCodeBlock = true
            codeIndent = markers.length
            fence = Option(m.group(1)).getOrElse(m.group(3))
            // the whole info string is kept, to fence the block again with it; the language is its first word
            val info = Option(m.group(2)).getOrElse(m.group(4)).trim
            codeBlockInfo = Option.when(info.nonEmpty)(info)
            codeBlockLanguage = info.split("\\s+").headOption.filter(w => w.nonEmpty && !w.contains('`'))
            codeStart = lineStart + markers.length

          case None =>
            // Check for heading
            headingOf(line) match {
              case Some((level, headingText)) =>
                // Save any accumulated content before heading
                flushProse()

                // Update heading hierarchy
                openHeadings = openHeadings.filter(_._1 < level) :+ (level -> headingText)

                // Add heading as its own section (will be merged with following content)
                appendProse(line)

              case None =>
                // Regular content line
                appendProse(line)
            }
        }
      }
      lineStart += line.length + 1
    }

    // Handle any remaining content
    if (inCodeBlock) endUnclosedCodeBlock()
    else flushProse()

    sections.toSeq
  }

  /**
   * Group sections into chunks respecting size limits. A chunk under `minChunkSize` takes the next section while the
   * two fit in `maxSize`, as [[SentenceChunker]]'s does, and a heading or paragraph under it goes into the code block
   * after it rather than stand alone (#3010).
   */
  private def groupSectionsIntoChunks(
    sections: Seq[MarkdownSection],
    config: ChunkingConfig
  ): Seq[MarkdownChunk] = {
    if (sections.isEmpty) {
      return Seq.empty
    }

    val chunks                         = new scala.collection.mutable.ArrayBuffer[MarkdownChunk]()
    var current: Option[MarkdownChunk] = None
    def currentLength: Int             = current.fold(0)(_.content.length)
    def flush(): Unit = {
      current.foreach(chunks += _)
      current = None
    }

    for (section <- sections) {
      val sectionText = if (section.isCodeBlock) {
        s"${section.fence}${section.fenceLabel.getOrElse("")}\n${section.content}\n${section.fence}"
      } else {
        section.content
      }
      val whole       = MarkdownChunk.of(section, sectionText)
      val separator   = if (current.isEmpty) "" else "\n\n"
      val wouldBeSize = currentLength + separator.length + sectionText.length
      val isSmall     = current.nonEmpty && currentLength < config.minChunkSize && wouldBeSize <= config.maxSize

      // Check if this section should be kept intact (code blocks when configured)
      val keepIntact = section.isCodeBlock && config.preserveCodeBlocks

      if (keepIntact && sectionText.length <= config.maxSize) {
        // the code block is its own chunk, with the prose before it when that is too small to stand alone
        if (isSmall) current = current.map(_.append(whole))
        else {
          flush()
          current = Some(whole)
        }
        flush()
      } else if (wouldBeSize <= config.targetSize || isSmall) {
        // Fits in current chunk, or the current chunk is too small to stand alone
        current = Some(current.fold(whole)(_.append(whole)))
        if (currentLength >= config.targetSize) flush()
      } else {
        // Current chunk is full (or empty): start a new one; a section over maxSize is force-split wherever it comes
        // (#3009)
        flush()
        if (sectionText.length <= config.maxSize) current = Some(whole)
        else chunks ++= splitSection(section, sectionText, config.maxSize)
      }
    }

    // Add remaining content
    flush()

    chunks.toSeq
  }

  /** The last chunk merged into the one before when it is under `minChunkSize`, neither is code, and both fit. */
  private def mergeSmallLast(chunks: Seq[MarkdownChunk], config: ChunkingConfig): Seq[MarkdownChunk] =
    chunks match {
      case init :+ prev :+ last
          if last.content.length < config.minChunkSize && !prev.isCodeBlock && !last.isCodeBlock &&
            prev.content.length + 2 + last.content.length <= config.maxSize =>
        init :+ prev.append(last)
      case _ => chunks
    }

  /**
   * Each chunk after the first starts with the end of the one before, as a slice of `text` from a word's start (#3010):
   * at most `overlap` characters, the blank line between them included, and never more than leaves the chunk within
   * `maxSize`. It stops at the first word that does not fit, never takes the whole chunk before, and is not added
   * to or from a code block, whose fences it would break.
   */
  private def withOverlap(text: String, chunks: Seq[MarkdownChunk], config: ChunkingConfig): Seq[MarkdownChunk] =
    if (config.overlap <= 0 || chunks.length <= 1) chunks
    else
      chunks.head +: chunks.sliding(2).toSeq.map {
        case Seq(prev, chunk)
            if !prev.isCodeBlock && !chunk.isCodeBlock && prev.end <= chunk.start &&
              text.substring(prev.end, chunk.start).isBlank =>
          val budget = math.min(config.overlap, config.maxSize - chunk.content.length)
          // the first word start after the previous chunk's start from which the overlap fits
          val from = ((prev.start + 1) until prev.end).find { p =>
            chunk.start - p <= budget && !Character.isWhitespace(text.charAt(p)) &&
            Character.isWhitespace(text.charAt(p - 1))
          }
          // the overlap's text comes from the sections of the chunk before whose text ends after it starts: their
          // hierarchies go first, so the chunk's headings cover all of its span
          from.fold(chunk) { p =>
            chunk.copy(
              content = text.substring(p, chunk.start) + chunk.content,
              start = p,
              headingPaths = prev.headingPaths.filter(_._2 > p) ++ chunk.headingPaths
            )
          }
        case Seq(_, chunk) => chunk
        case _             => chunks.last
      }

  /**
   * Force split text into chunks at word/line boundaries.
   */
  private def forceChunkText(text: String, maxSize: Int): Seq[ForceSplit.Part] =
    ForceSplit.parts(text, maxSize, byLine = true)

  /**
   * A section over `maxSize` in parts: a code block's content split by line and each part fenced again, so every part
   * is a code block a reader (or a model) can tell apart (#3010); any other section split as text. Each part's span
   * is the slice of the section it holds.
   */
  private def splitSection(section: MarkdownSection, sectionText: String, maxSize: Int): Seq[MarkdownChunk] = {
    def chunkOf(part: ForceSplit.Part, from: Int, wrap: String => String) =
      MarkdownChunk(
        wrap(part.text),
        from + part.start,
        from + part.end,
        Vector(section.headings -> (from + part.end)),
        section.isCodeBlock,
        section.language
      )
    if (!section.isCodeBlock) forceChunkText(sectionText, maxSize).map(chunkOf(_, section.start, identity))
    else {
      // the fence with its language, else a bare fence, else none: a fence that leaves no room for content would
      // push every part past maxSize (#3009)
      val close = "\n" + section.fence
      val fences = (section.fenceLabel.toSeq ++ section.language).distinct.map(l => s"${section.fence}$l\n") :+
        s"${section.fence}\n"
      fences.find(open => maxSize - open.length - close.length >= 1) match {
        case Some(open) =>
          forceChunkText(section.content, maxSize - open.length - close.length)
            .map(chunkOf(_, section.contentStart, open + _ + close))
        case None => forceChunkText(section.content, maxSize).map(chunkOf(_, section.contentStart, identity))
      }
    }
  }

}

/**
 * Internal representation of a markdown section, and the span `[start, end)` of the text it was cut from (a code
 * block's from its opening fence to its closing one); `contentStart` is where a code block's content starts.
 */
private case class MarkdownSection(
  content: String,
  headings: Seq[String],
  isCodeBlock: Boolean,
  language: Option[String],
  start: Int,
  end: Int,
  contentStart: Int,
  info: Option[String] = None
) {

  /**
   * What a code block is fenced again with: its whole info string (`scala title=Example.scala`), so none of it is lost
   * (#3947), else its language. An info string with a backtick, which only a tilde fence can have, would stop a
   * backtick fence being one, so it falls back to the language.
   */
  def fenceLabel: Option[String] = info.filterNot(_.contains('`')).orElse(language)

  /**
   * The fence a code block is wrapped in again. A block fenced with four backticks, or with tildes, can hold a line of
   * three, so this is not always three.
   */
  def fence: String = CodeFence.around(content)
}

private object MarkdownSection {
  def apply(
    content: String,
    headings: Seq[String],
    isCodeBlock: Boolean,
    language: Option[String],
    start: Int,
    end: Int
  ): MarkdownSection = MarkdownSection(content, headings, isCodeBlock, language, start, end, start)
}

/**
 * A chunk being built: its text, its span of the input, and the heading hierarchy of each section it holds, with
 * where that section's text in the chunk ends.
 */
private case class MarkdownChunk(
  content: String,
  start: Int,
  end: Int,
  headingPaths: Vector[(Seq[String], Int)],
  isCodeBlock: Boolean,
  language: Option[String]
) {

  /** This chunk then `next`, a blank line between: code if either is, with the later language. */
  def append(next: MarkdownChunk): MarkdownChunk =
    MarkdownChunk(
      content + "\n\n" + next.content,
      start,
      next.end,
      headingPaths ++ next.headingPaths,
      isCodeBlock || next.isCodeBlock,
      if (next.isCodeBlock) next.language else language
    )

  // a section under no heading adds no hierarchy
  def toDocumentChunk(index: Int, preserveHeadings: Boolean = true): DocumentChunk = {
    val base = ChunkMetadata(isCodeBlock = isCodeBlock, language = language)
      .withOffsets(start, end)
    val metadata =
      if (preserveHeadings) base.withSectionHeadings(headingPaths.map(_._1).filter(_.nonEmpty))
      else base
    DocumentChunk(content, index, metadata)
  }
}

private object MarkdownChunk {
  def of(section: MarkdownSection, text: String): MarkdownChunk =
    MarkdownChunk(
      text,
      section.start,
      section.end,
      Vector(section.headings -> section.end),
      section.isCodeBlock,
      section.language
    )
}

object MarkdownChunker {

  /**
   * Create a new markdown chunker.
   */
  def apply(): MarkdownChunker = new MarkdownChunker()
}
