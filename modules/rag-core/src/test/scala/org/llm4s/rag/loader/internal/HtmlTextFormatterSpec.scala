package org.llm4s.rag.loader.internal

import org.llm4s.chunking.{ ChunkingConfig, MarkdownChunker }
import org.llm4s.extract.DocumentExtractor
import org.llm4s.testutil.LinearTime
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets
import scala.concurrent.duration.*

/** #4226: the lists, tables and code of an HTML page reach the index whole, once, and with their structure. */
class HtmlTextFormatterSpec extends AnyFlatSpec with Matchers with EitherValues {

  private def text(html: String): String =
    HtmlContentExtractor.extract(s"<html><body><main>$html</main></body></html>", "https://example.com/").content

  private def lines(html: String): List[String] = text(html).linesIterator.toList

  "A list" should "write a nested list's items on lines of their own, indented a level at a time" in {
    lines(
      """<ul>
        |  <li>Fruit
        |    <ul><li>Apple<ul><li>Cox</li></ul></li><li>Pear</li></ul>
        |  </li>
        |  <li>Vegetables</li>
        |</ul>""".stripMargin
    ) shouldBe List("• Fruit", "  • Apple", "    • Cox", "  • Pear", "• Vegetables")
  }

  it should "keep a list placed straight inside a list, not in one of its items" in {
    lines("<ul><li>Fruit</li><ul><li>Apple</li><li>Pear</li></ul><li>Vegetables</li></ul>") shouldBe
      List("• Fruit", "  • Apple", "  • Pear", "• Vegetables")
  }

  it should "keep items inside a wrapper element, and text and elements beside the items" in {
    lines("<ul><div><li>One</li><li>Two</li></div></ul>") shouldBe List("• One", "• Two")
    lines("<ul>Before<li>One</li><p>Between</p><li>Two</li></ul>") shouldBe List("Before", "• One", "Between", "• Two")
    lines("<ol><div><li>One</li></div><div><li>Two</li></div></ol>") shouldBe List("1. One", "2. Two")
  }

  it should "keep the items of a <menu>, and items outside any list" in {
    lines("<menu><li>One</li><li>Two</li></menu>") shouldBe List("• One", "• Two")
    lines("<div><li>One</li><li>Two</li></div>") shouldBe List("• One", "• Two")
  }

  it should "join an item's paragraphs, and put the text after a nested list back in the item" in {
    lines("<ul><li><p>One</p><p>more</p></li></ul>") shouldBe List("• One more")
    lines("<ul><li>One<ul><li>Inner</li></ul><p>and</p><p>after</p></li></ul>") shouldBe
      List("• One", "  • Inner", "  and after")
  }

  it should "keep a table's rows and a quote's lines apart inside an item" in {
    lines("<ul><li>See<table><tr><td>a</td><td>b</td></tr><tr><td>c</td><td>d</td></tr></table></li></ul>") shouldBe
      List("• See", "  a | b", "  c | d")
    lines("<ul><li>He said<blockquote>Go</blockquote></li></ul>") shouldBe List("• He said", "  > Go")
  }

  it should "stay a list inside a quote" in {
    lines("<blockquote><ul><li>One<ul><li>Two</li></ul></li></ul></blockquote>") shouldBe List("> • One", ">   • Two")
  }

  it should "indent no further than its deepest level, and still keep every item" in {
    val depth  = HtmlTextFormatter.MaxIndent + 5
    val nested = lines((1 to depth).map(i => s"<ul><li>item$i").mkString)
    nested.map(_.trim) shouldBe (1 to depth).map(i => s"• item$i").toList
    nested.map(_.takeWhile(_ == ' ').length) shouldBe
      (0 until depth).map(level => 2 * math.min(level, HtmlTextFormatter.MaxIndent)).toList
  }

  "A quote" should "end no line in a space, and keep its paragraphs apart" in {
    lines("<blockquote><p>One</p><p>Two</p></blockquote>").distinct shouldBe List("> One", ">", "> Two")
    lines("<blockquote>Outer<blockquote>Inner</blockquote></blockquote>").distinct shouldBe
      List("> Outer", ">", "> > Inner")
  }

  it should "be marked no deeper than its deepest level, and still keep every line in order" in {
    val depth = HtmlTextFormatter.MaxQuoteDepth + 5
    val html =
      (1 to depth).map(n => s"<blockquote>in $n").mkString + (1 to depth).map(n => s"</blockquote>out $n").mkString
    val quoted = (1 to depth).map(n => "> " * math.min(n, HtmlTextFormatter.MaxQuoteDepth) + s"in $n")
    val after  = (1 to depth).map(n => "> " * math.min(depth - n, HtmlTextFormatter.MaxQuoteDepth) + s"out $n")
    lines(html).filter(_.exists(_.isLetter)) shouldBe (quoted ++ after).toList
  }

  it should "not multiply a page by the depth of its quotes (#4239)" in {
    val count = 50000
    val html  = "<blockquote>" * 480 + (1 to count).map(n => s"<br>line $n").mkString + "</blockquote>" * 480
    LinearTime.timed("480 nested quotes", 60.seconds) {
      val out = text(html)
      out.length should be < html.length * 5
      out.linesIterator.count(_.contains("line ")) shouldBe count
    }
  }

  "An item" should "have no line when it is empty" in {
    lines("<ul><li>One</li><li> </li><li>Two</li></ul>") shouldBe List("• One", "• Two")
  }

  "An ordered list" should "number its items as a browser does" in {
    lines("<ol><li>Stop</li><li>Copy</li><li>Start</li></ol>") shouldBe List("1. Stop", "2. Copy", "3. Start")
    lines("<ol start='3'><li>Three</li><li value='7'>Seven</li><li>Eight</li></ol>") shouldBe
      List("3. Three", "7. Seven", "8. Eight")
    lines("<ol reversed><li>Three</li><li>Two</li><li>One</li></ol>") shouldBe List("3. Three", "2. Two", "1. One")
    lines("<ol start='x'><li>One</li></ol>") shouldBe List("1. One")
  }

  it should "count an empty item it leaves out" in {
    lines("<ol><li>One</li><li></li><li>Three</li></ol>") shouldBe List("1. One", "3. Three")
  }

  it should "number a nested list on its own" in {
    lines("<ol><li>One<ol><li>In</li></ol></li><li>Two<ul><li>Dot</li></ul></li></ol>") shouldBe
      List("1. One", "  1. In", "2. Two", "  • Dot")
  }

  it should "use the letters or roman numerals its type asks for" in {
    lines("<ol type='a'><li>First</li><li>Second</li></ol>") shouldBe List("a. First", "b. Second")
    lines("<ol type='I' start='4'><li>Four</li></ol>") shouldBe List("IV. Four")
    HtmlTextFormatter.label(26, "a") shouldBe "z"
    HtmlTextFormatter.label(27, "a") shouldBe "aa"
    HtmlTextFormatter.label(703, "A") shouldBe "AAA"
    HtmlTextFormatter.label(1994, "i") shouldBe "mcmxciv"
    HtmlTextFormatter.label(4000, "i") shouldBe "4000"
    HtmlTextFormatter.label(0, "a") shouldBe "0"
    HtmlTextFormatter.label(-2, "1") shouldBe "-2"
  }

  "A table" should "keep its caption, before its rows" in {
    lines("<table><caption>Limits, <b>2026</b></caption><tr><th>Plan</th><th>Rate</th></tr></table>") shouldBe
      List("Limits, 2026", "Plan | Rate")
  }

  it should "write a table nested in a cell once" in {
    val content = text("<table><tr><td><table><tr><td>x1</td><td>y1</td></tr></table></td><td>z1</td></tr></table>")
    Seq("x1", "y1", "z1").foreach(cell => content.split(cell, -1).length shouldBe 2)
    (content.linesIterator.toList should contain).allOf("x1 | y1", "z1")
  }

  it should "read the rows of every row group" in {
    lines(
      "<table><thead><tr><th>h</th></tr></thead><tbody><tr><td>b</td></tr></tbody><tfoot><tr><td>f</td></tr></tfoot></table>"
    ) shouldBe List("h", "b", "f")
  }

  it should "keep a data row on one line, whatever its cells hold" in {
    lines("<table><tr><td>a<br>b</td><td><p>c</p><p>d</p></td><td></td><td>e</td></tr></table>") shouldBe
      List("a b | c d | | e")
    lines("<table><tr><td>Colours</td><td><ul><li>red</li><li>blue</li></ul></td></tr></table>") shouldBe
      List("Colours | • red • blue")
    lines("<table><tr><td><pre>ls -l $HOME</pre></td><td>lists files</td></tr></table>") shouldBe
      List("ls -l $HOME | lists files")
    lines("<table><tr><th><h3>Name</h3></th><th>Type</th></tr></table>") shouldBe List("Name | Type")
  }

  it should "write no line for a row whose cells are all empty" in {
    lines("<table><tr><td>a</td><td>b</td></tr><tr><td></td><td> </td></tr></table>") shouldBe List("a | b")
  }

  it should "keep the structure of a page laid out in one" in {
    lines("<table><tr><td><h1>Title</h1><p>One</p><p>Two</p><ul><li>Item</li></ul></td></tr></table>") shouldBe
      List("Title", "", "One", "", "Two", "", "• Item")
    lines("<table><tr><td>Side</td><td><h2>Title</h2><p>Body</p></td></tr></table>") shouldBe
      List("Side", "", "Title", "", "Body")
  }

  it should "keep code in a cell, as highlighters write it beside its line numbers, with its indentation" in {
    val content = text(
      "<table><tr><td class='gutter'><pre>1\n2</pre></td><td class='code'><pre>def f():\n    return 1</pre></td></tr></table>"
    )
    content should include("```\ndef f():\n    return 1\n```")
  }

  "A pre" should "start a line for each block element a highlighter wraps a line of code in" in {
    text("<pre><code><div>npm install</div><div>npm start</div></code></pre>") shouldBe
      "```\nnpm install\nnpm start\n```"
    // Expressive Code: nested blocks, and a blank line written as a newline of its own
    text(
      "<pre><code><div class='ec-line'><div class='code'>if x:</div></div><div class='ec-line'><div class='code'>\n" +
        "</div></div><div class='ec-line'><div class='code'><span>  </span>y()</div></div></code></pre>"
    ) shouldBe "```\nif x:\n\n  y()\n```"
  }

  it should "add no line where the lines already end in a newline or a <br>" in {
    text("<pre><div>a\n</div><div>b\n</div></pre>") shouldBe "```\na\nb\n```"
    text("<pre>a<br>b<br><br>c</pre>") shouldBe "```\na\nb\n\nc\n```"
    text("<pre><span>a</span>\n<span>  b</span></pre>") shouldBe "```\na\n  b\n```"
  }

  it should "stay whole inside a nested list" in {
    text("<ul><li>A<ul><li>Run:<pre>x\n  y</pre>then</li></ul></li></ul>") shouldBe
      "• A\n  • Run:\n```\nx\n  y\n```\nthen"
    text("<ul><li>A<ul><li>B</li></ul><pre>x\n  y</pre></li></ul>") shouldBe "• A\n  • B\n```\nx\n  y\n```"
  }

  it should "be fenced with more backticks than any line of them it holds, as a page about Markdown shows one" in {
    text("<pre>```bash\nnpm install\n```</pre>") shouldBe "````\n```bash\nnpm install\n```\n````"
    text("<pre>  `````\nx\n  `````</pre>") shouldBe "``````\n  `````\nx\n  `````\n``````"
    // none of these lines would close a fence of three
    text("<pre>```bash\n    ```\na ``` b</pre>") shouldBe "```\n```bash\n    ```\na ``` b\n```"
  }

  it should "leave the rest of the page as it was for MarkdownChunker when it shows a fenced block" in {
    val page = text(
      "<p>Write a block:</p><pre>```bash\nnpm install\n```</pre><p>Then run it.</p><pre>npm start</pre><p>Done.</p>"
    )
    val config = ChunkingConfig(targetSize = 40, maxSize = 80, overlap = 0, minChunkSize = 0)
    MarkdownChunker().chunk(page, config).map(c => c.metadata.isCodeBlock -> c.content) shouldBe Seq(
      false -> "Write a block:",
      true  -> "````\n```bash\nnpm install\n```\n````",
      false -> "Then run it.",
      true  -> "```\nnpm start\n```",
      false -> "Done."
    )
  }

  "Extraction" should "leave out a <template>, which a browser never shows" in {
    text("<p>Shown</p><template><p>Not shown</p></template>") shouldBe "Shown"
  }

  it should "separate a legend, and the text either side of a rule" in {
    lines("<fieldset><legend>Address</legend>Street</fieldset>") shouldBe List("Address", "", "Street")
    lines("<div>Above<hr>Below</div>") shouldBe List("Above", "", "Below")
  }

  it should "output none of its own markers, nor act on the page's" in {
    val content = text("<p>&#xE001;a&#xE002;b</p><pre>c&#xE001;d</pre><ul><li>e<ul><li>f</li></ul></li></ul>")
    content shouldBe "ab\n\n```\ncd\n```\n\n• e\n  • f"
  }

  it should "reach every consumer: an HTML file is extracted the same way" in {
    val html = "<html><body><ol><li>Stop<ul><li>Wait</li></ul></li><li>Start</li></ol></body></html>"
    DocumentExtractor.default
      .extract(html.getBytes(StandardCharsets.UTF_8), "steps.html", Some("text/html"))
      .value
      .text shouldBe "1. Stop\n  • Wait\n2. Start"
  }

  it should "finish promptly on deeply nested and very long lists and tables" in {
    Seq(
      "<ul><li>a" * 15000,
      "<table><tr><td>a" * 15000,
      "<ul><li>a<ul><li>b</li></ul>" + "c<br>" * 200000 + "</li></ul>",
      "<table>" + "<tr><td>a</td><td>b</td></tr>" * 30000 + "</table>"
    ).foreach(html => LinearTime.timed(html.take(20), 60.seconds)(text(html)))
  }
}
