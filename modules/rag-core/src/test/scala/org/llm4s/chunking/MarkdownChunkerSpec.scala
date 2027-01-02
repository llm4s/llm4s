package org.llm4s.chunking

import org.llm4s.testutil.{ LinearTime, PerformanceTest }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class MarkdownChunkerSpec extends AnyFlatSpec with Matchers {

  val chunker: DocumentChunker = MarkdownChunker()

  // each section is a chunk of its own
  private val sections = ChunkingConfig(targetSize = 1, maxSize = 200, overlap = 0, minChunkSize = 0)

  private def codeAndText(text: String): Seq[(Boolean, String)] =
    chunker.chunk(text, sections).map(c => c.metadata.isCodeBlock -> c.content)

  "MarkdownChunker" should "handle empty text" in {
    val chunks = chunker.chunk("")

    chunks shouldBe empty
  }

  it should "return single chunk for short text" in {
    val text   = "# Heading\n\nShort paragraph."
    val chunks = chunker.chunk(text, ChunkingConfig(targetSize = 500, overlap = 0))

    chunks should have size 1
    chunks.head.content should include("# Heading")
    chunks.head.content should include("Short paragraph")
  }

  it should "detect heading levels" in {
    val text = """# Level 1
                 |
                 |Content under level 1.
                 |
                 |## Level 2
                 |
                 |Content under level 2.
                 |
                 |### Level 3
                 |
                 |Content under level 3.""".stripMargin

    val chunks = chunker.chunk(text, ChunkingConfig(targetSize = 100, maxSize = 200, overlap = 0))

    chunks.nonEmpty shouldBe true
    // Should track heading hierarchy
    val allContent = chunks.map(_.content).mkString("\n")
    allContent should include("# Level 1")
    allContent should include("## Level 2")
    allContent should include("### Level 3")
  }

  it should "track heading hierarchy in metadata" in {
    val text = """# Main Title
                 |
                 |Introduction text.
                 |
                 |## Section 1
                 |
                 |Section 1 content.""".stripMargin

    val chunks = chunker.chunk(text, ChunkingConfig(targetSize = 200, maxSize = 400, overlap = 0))

    chunks.nonEmpty shouldBe true
    // Later chunks should have headings in metadata
    chunks.exists(_.metadata.headings.nonEmpty) shouldBe true
  }

  it should "omit heading metadata when preserveHeadings is false while preserving chunk boundaries (#4670)" in {
    val text = "# Guide\n\nIntro text.\n\n## Refunds\n\nAllow five days.\n\n## Use\n\nRun it."
    val on   = ChunkingConfig(targetSize = 40, maxSize = 80, overlap = 10, minChunkSize = 0)
    val off  = on.copy(preserveHeadings = false)

    val onChunks  = chunker.chunk(text, on)
    val offChunks = chunker.chunk(text, off)

    onChunks.exists(_.metadata.headings.nonEmpty) shouldBe true
    onChunks.exists(_.metadata.allHeadings.nonEmpty) shouldBe true

    offChunks.size shouldBe onChunks.size
    offChunks.foreach { c =>
      c.metadata.headings shouldBe empty
      c.metadata.sectionHeadings shouldBe empty
      c.metadata.allHeadings shouldBe empty
    }
    offChunks.map(c => (c.index, c.content, c.metadata.startOffset, c.metadata.endOffset)) shouldBe
      onChunks.map(c => (c.index, c.content, c.metadata.startOffset, c.metadata.endOffset))
  }

  it should "omit heading metadata on merged, split, and code-block chunks when preserveHeadings is false (#4670)" in {
    val longBody = (1 to 10).map(i => s"Line $i of a long section.").mkString("\n")
    val text =
      s"""# Guide
         |
         |## Install
         |
         |```bash
         |echo hi
         |```
         |
         |## Usage
         |
         |$longBody
         |
         |## End
         |
         |Tail.""".stripMargin
    val on  = ChunkingConfig(targetSize = 80, maxSize = 100, overlap = 0, minChunkSize = 30, preserveCodeBlocks = true)
    val off = on.copy(preserveHeadings = false)

    val onChunks  = chunker.chunk(text, on)
    val offChunks = chunker.chunk(text, off)

    onChunks.exists(_.metadata.isCodeBlock) shouldBe true
    onChunks.exists(c => c.metadata.isCodeBlock && c.metadata.headings.nonEmpty) shouldBe true
    onChunks.exists(_.metadata.sectionHeadings.nonEmpty) shouldBe true

    offChunks.foreach { c =>
      c.metadata.headings shouldBe empty
      c.metadata.sectionHeadings shouldBe empty
      c.metadata.allHeadings shouldBe empty
    }
    offChunks.map(c =>
      (c.index, c.content, c.metadata.startOffset, c.metadata.endOffset, c.metadata.isCodeBlock, c.metadata.language)
    ) shouldBe
      onChunks.map(c =>
        (c.index, c.content, c.metadata.startOffset, c.metadata.endOffset, c.metadata.isCodeBlock, c.metadata.language)
      )
  }

  it should "keep code blocks intact when possible" in {
    val text = """# Code Example
                 |
                 |Here is some code:
                 |
                 |```scala
                 |def hello(): Unit = {
                 |  println("Hello, World!")
                 |}
                 |```
                 |
                 |More text after code.""".stripMargin

    val chunks =
      chunker.chunk(text, ChunkingConfig(targetSize = 300, maxSize = 500, overlap = 0, preserveCodeBlocks = true))

    chunks.nonEmpty shouldBe true
    // Code block should be intact
    val codeChunk = chunks.find(_.content.contains("def hello()"))
    codeChunk shouldBe defined
    codeChunk.get.content should include("println")
    codeChunk.get.content should include("}")
  }

  it should "mark code blocks in metadata" in {
    val text = """```python
                 |print("Hello")
                 |```""".stripMargin

    val chunks =
      chunker.chunk(text, ChunkingConfig(targetSize = 200, maxSize = 400, overlap = 0, preserveCodeBlocks = true))

    chunks should have size 1
    chunks.head.metadata.isCodeBlock shouldBe true
    chunks.head.metadata.language shouldBe Some("python")
  }

  it should "detect code block language" in {
    val text = """```javascript
                 |console.log("test");
                 |```""".stripMargin

    val chunks =
      chunker.chunk(text, ChunkingConfig(targetSize = 200, maxSize = 400, overlap = 0, preserveCodeBlocks = true))

    chunks should have size 1
    chunks.head.metadata.language shouldBe Some("javascript")
  }

  it should "handle code blocks without language" in {
    val text = """```
                 |plain code
                 |```""".stripMargin

    val chunks =
      chunker.chunk(text, ChunkingConfig(targetSize = 200, maxSize = 400, overlap = 0, preserveCodeBlocks = true))

    chunks should have size 1
    chunks.head.metadata.isCodeBlock shouldBe true
    // Language can be None or Some("") for code blocks without language specification
    chunks.head.metadata.language should (equal(None).or(equal(Some(""))))
  }

  it should "split large code blocks when necessary" in {
    val longCode = "x = 1\n" * 100
    val text     = s"```python\n$longCode```"

    val chunks =
      chunker.chunk(text, ChunkingConfig(targetSize = 100, maxSize = 200, overlap = 0, preserveCodeBlocks = true))

    // Should split because it exceeds maxSize
    chunks.size should be > 1
  }

  it should "handle nested heading levels" in {
    val text = """# Top
                 |## Sub 1
                 |Content 1
                 |## Sub 2
                 |Content 2
                 |# New Top
                 |Content under new top.""".stripMargin

    val chunks = chunker.chunk(text, ChunkingConfig(targetSize = 50, maxSize = 100, overlap = 0))

    chunks.nonEmpty shouldBe true
    // Heading hierarchy should reset when going back to higher level
    // The last chunk should have "New Top" in its hierarchy
    val allContent = chunks.map(_.content).mkString("\n")
    allContent should include("# New Top")
  }

  // the heading path of each section of `text`, whether or not its sections share a chunk
  private def headingPaths(text: String): Seq[Seq[String]] =
    chunker
      .chunk(text, ChunkingConfig(targetSize = 400, maxSize = 800, overlap = 0))
      .flatMap(_.metadata.allHeadings)

  it should "leave a heading's closing sequence of #s out of its text (#4257)" in {
    val closed = Seq("## Install ##", "## Install #", "## Install ########", "## Install ##   ", "## Install ##\r")

    closed.foreach(line => withClue(line)(headingPaths(s"$line\n\nGet it.") shouldBe Seq(Seq("Install"))))
  }

  it should "keep a # that is part of the heading's text (#4257)" in {
    val headings = Seq("About C#", "Issue #12", "# of retries", "Escaped \\#")

    headings.foreach(text => withClue(text)(headingPaths(s"# $text\n\nBody.") shouldBe Seq(Seq(text))))
  }

  it should "read a heading indented by up to three spaces (#4257)" in {
    (1 to 3).foreach { indent =>
      val text   = s"# Guide\n\nIntro.\n\n${" " * indent}## Install\n\nGet it."
      val chunks = chunker.chunk(text, ChunkingConfig(targetSize = 30, maxSize = 40, overlap = 0, minChunkSize = 0))

      withClue(s"indent $indent: ") {
        chunks.map(_.metadata.headings) shouldBe Seq(Seq("Guide"), Seq("Guide", "Install"))
        chunks.map(_.content) shouldBe Seq("# Guide\n\nIntro.", "## Install\n\nGet it.")
        chunks.map(c => c.metadata.startOffset.zip(c.metadata.endOffset).map(text.substring(_, _))) shouldBe
          chunks.map(c => Some(c.content))
      }
    }
  }

  it should "read a line indented by four spaces as text, not a heading (#4257)" in {
    headingPaths("# Guide\n\n    ## Install\n\nGet it.") shouldBe Seq(Seq("Guide"))
  }

  it should "read a heading line with no text but a closing sequence as text, as it does ## alone (#4257)" in {
    Seq("##", "## ##", "##   ").foreach { line =>
      withClue(s"'$line': ")(headingPaths(s"# Guide\n\n$line\n\nBody.") shouldBe Seq(Seq("Guide")))
    }
  }

  // a bare carriage return, which `.` does not match, stops this line being a heading
  private def spacedHeadingLine(spaces: Int): String = "# " + " " * spaces + "a\rb"

  it should "read a heading line in time linear in its spaces (#4275)" taggedAs PerformanceTest in {
    LinearTime.assertLinear("spaces after a #", spacedHeadingLine(2500), spacedHeadingLine(10000))(chunker.chunk(_))
  }

  // 100 KB, not the usual 1 MB: that takes hours, not minutes, if the time is quadratic again
  it should "read a heading line with 100,000 spaces without hanging (#4275)" in {
    LinearTime.timed("100,000 spaces after a #") {
      chunker.chunk(spacedHeadingLine(100000)).flatMap(_.metadata.headings) shouldBe empty
    }
  }

  // a bare carriage return, which `.` does not match, stops this line opening a fence
  private def tildeLine(tildes: Int): String = "~" * tildes + "a\rb"

  it should "read a line of tildes in time linear in its length (#4302)" taggedAs PerformanceTest in {
    LinearTime.assertLinear("tildes that open no fence", tildeLine(2500), tildeLine(10000))(chunker.chunk(_))
  }

  // 100 KB, not the usual 1 MB: that takes hours, not minutes, if the time is quadratic again
  it should "read a line of 100,000 tildes without hanging (#4302)" in {
    LinearTime.timed("100,000 tildes that open no fence") {
      chunker.chunk(tildeLine(100000)).filter(_.metadata.isCodeBlock) shouldBe empty
    }
  }

  it should "handle unclosed code blocks" in {
    val text = """```scala
                 |val x = 1
                 |// missing closing fence"""

    val chunks = chunker.chunk(text)

    chunks.nonEmpty shouldBe true
    // Should handle gracefully without crashing
    chunks.head.content should include("val x = 1")
  }

  // the letters and digits of `text`, each with how many times it appears
  private def letters(text: String): Map[Char, Int] =
    text.filter(_.isLetterOrDigit).groupBy(identity).view.mapValues(_.length).toMap

  it should "read a line that starts with inline triple-backtick code as text, not a fence (#3947)" in {
    val text   = "```npm install``` then run it.\n\nNext paragraph here."
    val chunks = chunker.chunk(text, ChunkingConfig())
    letters(chunks.map(_.content).mkString) shouldBe letters(text)
    chunks.map(_.content).mkString should include("```npm install``` then run it.")
    chunks.foreach(_.metadata.isCodeBlock shouldBe false)
  }

  it should "not turn the prose after such a line into a code block (#3947)" in {
    val text =
      "```x``` is the flag.\n\nPlain prose follows here.\n\n```bash\nls -la\n```\n\nClosing words."
    val chunks = chunker.chunk(text, ChunkingConfig(targetSize = 30, maxSize = 60, overlap = 0, minChunkSize = 0))
    letters(chunks.map(_.content).mkString) shouldBe letters(text)
    val code = chunks.filter(_.metadata.isCodeBlock)
    code.map(_.content) shouldBe Seq("```bash\nls -la\n```")
    code.map(_.metadata.language) shouldBe Seq(Some("bash"))
  }

  it should "keep a fence's whole info string, with its first word as the language (#3947)" in {
    val text   = "Intro.\n\n```scala title=Example.scala\nval x = 1\n```\n\nOutro."
    val chunks = chunker.chunk(text, ChunkingConfig(minChunkSize = 0))
    letters(chunks.map(_.content).mkString) shouldBe letters(text)
    val code = chunks.filter(_.metadata.isCodeBlock)
    code.map(_.content) shouldBe Seq("```scala title=Example.scala\nval x = 1\n```")
    code.map(_.metadata.language) shouldBe Seq(Some("scala"))
  }

  it should "keep the whole info string on every part of a code block it splits (#3947)" in {
    val text   = "```scala title=Big.scala\n" + (1 to 40).map(i => s"val v$i = $i").mkString("\n") + "\n```"
    val chunks = chunker.chunk(text, ChunkingConfig(targetSize = 100, maxSize = 120, overlap = 0, minChunkSize = 0))
    chunks.size should be > 1
    chunks.foreach { c =>
      c.content should startWith("```scala title=Big.scala\n")
      c.content.length should be <= 120
      c.metadata.language shouldBe Some("scala")
    }
  }

  it should "still open a tilde fence whose info string holds a backtick, fenced again with its language (#3947)" in {
    val text   = "Intro.\n\n~~~py `x`\nprint(1)\n~~~\n\nOutro."
    val chunks = chunker.chunk(text, ChunkingConfig(minChunkSize = 0))
    val code   = chunks.filter(_.metadata.isCodeBlock)
    code.map(_.content) shouldBe Seq("```py\nprint(1)\n```")
    code.map(_.metadata.language) shouldBe Seq(Some("py"))
  }

  it should "read a fence opened on a list item's line, and the text after the block as text (#4276)" in
    Seq("1. ", "- ", "* ", "+ ", "2) ", " - ", "10.  ", "- 1. ").foreach { marker =>
      withClue(s"[$marker] ") {
        val in     = " " * marker.length
        val block  = s"```bash\n$in# install deps\n${in}npm i\n$in```"
        val text   = s"# T\n\n$marker$block\n\nafter"
        val chunks = chunker.chunk(text, sections)

        chunks.map(c => c.metadata.isCodeBlock -> c.content) shouldBe Seq(
          false -> s"# T\n\n${marker.stripTrailing}",
          true  -> s"```bash\n$in# install deps\n${in}npm i\n```",
          false -> "after"
        )
        chunks.map(_.metadata.headings) shouldBe Seq.fill(3)(Seq("T"))
        chunks(1).metadata.language shouldBe Some("bash")
        chunks.map(c =>
          c.metadata.startOffset.zip(c.metadata.endOffset).map { case (a, b) => text.substring(a, b) }
        ) shouldBe
          Seq(Some(s"# T\n\n${marker.stripTrailing}"), Some(block), Some("after"))
      }
    }

  it should "read the blocks of several list items" in {
    codeAndText("- ```\n  a\n  ```\n- ~~~\n  b\n  ~~~\n- c") shouldBe
      Seq(false -> "-", true -> "```\n  a\n```", false -> "-", true -> "```\n  b\n```", false -> "- c")
  }

  it should "end an unclosed block with the list item it is in" in {
    codeAndText("- ```\n  a\n\n  b\nafter\n\n# H") shouldBe
      Seq(false -> "-", true -> "```\n  a\n\n  b\n```", false -> "after", false -> "# H")
    codeAndText("- ```\n   \nafter") shouldBe Seq(false -> "-", false -> "after")
  }

  it should "keep a line indented with a tab in the list item's block" in {
    codeAndText("1. ```make\n\tall:\n   ```\nafter") shouldBe
      Seq(false -> "1.", true -> "```make\n\tall:\n```", false -> "after")
  }

  it should "leave a line that only looks like a list item with a fence as text" in
    Seq("-```\nx", "1.```\nx", "-     ```\nx", "- ```npm i``` then run it\nx").foreach { text =>
      codeAndText(text) shouldBe Seq(false -> text)
    }

  it should "read a long line of list markers without overflowing the stack" in {
    val chunks = chunker.chunk("- " * 50000, ChunkingConfig(targetSize = 200000, maxSize = 200000, overlap = 0))
    chunks.map(_.metadata.isCodeBlock) shouldBe Seq(false)
  }

  it should "fence a block again with more backticks than any line of its content, so that line does not close it" in {
    val example = "```scala\nval x = 1\n```"
    Seq("````markdown\n" + example + "\n````", "~~~markdown\n" + example + "\n~~~").foreach { block =>
      withClue(block) {
        val chunks = chunker.chunk("Intro.\n\n" + block + "\n\nOutro.", ChunkingConfig(minChunkSize = 0))
        chunks.filter(_.metadata.isCodeBlock).map(_.content) shouldBe Seq("````markdown\n" + example + "\n````")
      }
    }
    // a line of five backticks takes a fence of six; a run inside a line closes nothing, so three still do
    val five = chunker.chunk("~~~\n`````\n~~~", ChunkingConfig(minChunkSize = 0))
    five.map(_.content) shouldBe Seq("``````\n`````\n``````")
    val inline = chunker.chunk("````\nuse ```` here\n````", ChunkingConfig(minChunkSize = 0))
    inline.map(_.content) shouldBe Seq("```\nuse ```` here\n```")
  }

  it should "use that longer fence on every part of a code block it splits" in {
    val lines  = (1 to 40).map(i => s"val v$i = $i")
    val text   = "````markdown\n```scala\n" + lines.mkString("\n") + "\n```\n````"
    val chunks = chunker.chunk(text, ChunkingConfig(targetSize = 100, maxSize = 120, overlap = 0, minChunkSize = 0))
    chunks.size should be > 1
    chunks.foreach { c =>
      c.content should startWith("````markdown\n")
      c.content should endWith("\n````")
      c.content.length should be <= 120
    }
    // nothing of the block is lost: its lines come back in order from the parts' bodies
    chunks.flatMap(_.content.linesIterator.toVector.drop(1).dropRight(1)) shouldBe ("```scala" +: lines :+ "```")
  }

  it should "preserve list structure" in {
    val text = """# Shopping List
                 |
                 |- Apples
                 |- Bananas
                 |- Oranges""".stripMargin

    val chunks = chunker.chunk(text, ChunkingConfig(targetSize = 200, maxSize = 400, overlap = 0))

    chunks should have size 1
    val content = chunks.head.content
    content should include("- Apples")
    content should include("- Bananas")
    content should include("- Oranges")
  }

  it should "handle mixed content" in {
    val text = """# Title
                 |
                 |Paragraph text.
                 |
                 |```python
                 |code()
                 |```
                 |
                 |More text.
                 |
                 |- List item 1
                 |- List item 2""".stripMargin

    val chunks = chunker.chunk(text, ChunkingConfig(targetSize = 100, maxSize = 200, overlap = 0))

    chunks.nonEmpty shouldBe true
    val allContent = chunks.map(_.content).mkString("\n")
    allContent should include("# Title")
    allContent should include("code()")
    allContent should include("- List item")
  }

  it should "assign sequential indices" in {
    val text = """# Section 1
                 |Content 1
                 |
                 |# Section 2
                 |Content 2
                 |
                 |# Section 3
                 |Content 3""".stripMargin

    val chunks = chunker.chunk(text, ChunkingConfig(targetSize = 30, maxSize = 60, overlap = 0))

    chunks.zipWithIndex.foreach { case (chunk, expectedIdx) =>
      chunk.index shouldBe expectedIdx
    }
  }

  "ChunkerFactory" should "create markdown chunker" in {
    val chunker = ChunkerFactory.markdown()
    chunker shouldBe a[MarkdownChunker]
  }

  it should "create markdown chunker by name" in {
    val chunker = ChunkerFactory.create("markdown")
    chunker shouldBe defined
    chunker.get shouldBe a[MarkdownChunker]
  }

  it should "create markdown chunker by strategy enum" in {
    val chunker = ChunkerFactory.create(ChunkerFactory.Strategy.Markdown)
    chunker shouldBe a[MarkdownChunker]
  }

  it should "auto-detect markdown content and return MarkdownChunker" in {
    val markdownText = "# Heading\n\nSome text with ```code``` blocks."
    val chunker      = ChunkerFactory.auto(markdownText)

    chunker shouldBe a[MarkdownChunker]
  }
}
