package org.llm4s.rag.loader.internal

import org.llm4s.testutil.LinearTime
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration._

class HtmlContentExtractorSpec extends AnyFlatSpec with Matchers {

  // =========================================================================
  // Title extraction
  // =========================================================================

  "HtmlContentExtractor" should "extract title from <title> tag" in {
    val html   = "<html><head><title>My Page</title></head><body>Content</body></html>"
    val result = HtmlContentExtractor.extract(html, "http://example.com")
    result.title shouldBe "My Page"
  }

  it should "fall back to <h1> when no <title> tag" in {
    val html   = "<html><body><h1>Heading Title</h1><p>Content</p></body></html>"
    val result = HtmlContentExtractor.extract(html, "http://example.com")
    result.title shouldBe "Heading Title"
  }

  it should "fall back to og:title when no <title> or <h1>" in {
    val html = """<html><head><meta property="og:title" content="OG Title"></head><body><p>Content</p></body></html>"""
    val result = HtmlContentExtractor.extract(html, "http://example.com")
    result.title shouldBe "OG Title"
  }

  it should "return empty string when no title source available" in {
    val html   = "<html><body><p>Content only</p></body></html>"
    val result = HtmlContentExtractor.extract(html, "http://example.com")
    result.title shouldBe ""
  }

  // =========================================================================
  // Description extraction
  // =========================================================================

  it should "extract meta description" in {
    val html = """<html><head><meta name="description" content="Page description"></head><body>Content</body></html>"""
    val result = HtmlContentExtractor.extract(html, "http://example.com")
    result.description shouldBe Some("Page description")
  }

  it should "fall back to og:description" in {
    val html =
      """<html><head><meta property="og:description" content="OG desc"></head><body>Content</body></html>"""
    val result = HtmlContentExtractor.extract(html, "http://example.com")
    result.description shouldBe Some("OG desc")
  }

  it should "return None when no description" in {
    val html   = "<html><body>Content</body></html>"
    val result = HtmlContentExtractor.extract(html, "http://example.com")
    result.description shouldBe None
  }

  // =========================================================================
  // Content extraction - element removal
  // =========================================================================

  it should "remove script tags from content" in {
    val html   = "<html><body><p>Visible</p><script>alert('hidden')</script></body></html>"
    val result = HtmlContentExtractor.extract(html, "http://example.com")
    (result.content should not).include("alert")
    result.content should include("Visible")
  }

  it should "remove style tags from content" in {
    val html   = "<html><body><style>.hidden{display:none}</style><p>Visible</p></body></html>"
    val result = HtmlContentExtractor.extract(html, "http://example.com")
    (result.content should not).include("display:none")
  }

  it should "remove nav elements" in {
    val html   = "<html><body><nav>Menu items</nav><p>Main content</p></body></html>"
    val result = HtmlContentExtractor.extract(html, "http://example.com")
    (result.content should not).include("Menu items")
    result.content should include("Main content")
  }

  it should "remove footer elements" in {
    val html   = "<html><body><p>Content</p><footer>Footer text</footer></body></html>"
    val result = HtmlContentExtractor.extract(html, "http://example.com")
    (result.content should not).include("Footer text")
  }

  it should "remove elements with role=navigation" in {
    val html   = """<html><body><div role="navigation">Nav</div><p>Content</p></body></html>"""
    val result = HtmlContentExtractor.extract(html, "http://example.com")
    (result.content should not).include("Nav")
  }

  it should "remove elements with aria-hidden=true" in {
    val html   = """<html><body><div aria-hidden="true">Hidden</div><p>Visible</p></body></html>"""
    val result = HtmlContentExtractor.extract(html, "http://example.com")
    (result.content should not).include("Hidden")
  }

  it should "remove cookie banner elements" in {
    val html   = """<html><body><div class="cookie-banner">Accept cookies</div><p>Content</p></body></html>"""
    val result = HtmlContentExtractor.extract(html, "http://example.com")
    (result.content should not).include("Accept cookies")
  }

  it should "keep a heading written as a button, as an accordion's is" in {
    val html =
      """<main><h1>FAQ</h1>
        |<h2 class="accordion-header"><button type="button" aria-expanded="true">How do I get a refund?</button></h2>
        |<div class="accordion-body">Write to us within 30 days.</div></main>""".stripMargin
    HtmlContentExtractor.extract(html, "http://example.com").content shouldBe
      "FAQ\n\nHow do I get a refund?\n\nWrite to us within 30 days."
  }

  it should "remove a control beside a heading's text, keeping the heading" in {
    val pages = Seq(
      "<main><h2>Install <button>Copy link</button></h2><p>Run it.</p></main>" -> "Install\n\nRun it.",
      """<main><h3><a href="#x">Title</a><button>Edit</button><button>Share</button></h3><p>Run it.</p></main>""" ->
        "Title\n\nRun it.",
      "<main><details><summary>Q1 <button>Expand</button></summary><p>Run it.</p></details></main>" -> "Q1\n\nRun it."
    )
    pages.foreach { case (html, expected) =>
      withClue(html)(HtmlContentExtractor.extract(html, "http://example.com").content shouldBe expected)
    }
  }

  it should "not slow down on a heading that holds many buttons" in {
    val html = "<main><h2>T" + "<button>a</button>" * 64000 + "</h2></main>"
    LinearTime.timed("64,000 buttons in one heading", 60.seconds) {
      HtmlContentExtractor.extract(html, "http://example.com").content shouldBe "T"
    }
  }

  it should "read role=main as the content, as it reads <main>" in {
    val html =
      """<body><div role="main"><div class="header"><h1>Release 2.0</h1></div><p>Body.</p>
        |<aside><p>This deletes every backup.</p></aside></div></body>""".stripMargin
    HtmlContentExtractor.extract(html, "http://example.com").content shouldBe
      "Release 2.0\n\nBody.\n\nThis deletes every backup."
  }

  it should "remove a button that is not a heading" in {
    val html = "<main><p>Run ls.</p><button>Copy</button></main>"
    HtmlContentExtractor.extract(html, "http://example.com").content shouldBe "Run ls."
  }

  it should "keep a callout written as an aside in the content" in {
    val html =
      """<main><p>Run the command.</p><aside aria-label="Caution"><p>This deletes every backup.</p></aside></main>"""
    HtmlContentExtractor.extract(html, "http://example.com").content shouldBe
      "Run the command.\n\nThis deletes every backup."
  }

  it should "remove an aside of links, or one outside the content" in {
    val html =
      """<body><aside>About the author</aside><main><p>Text.</p>
        |<aside>See also <a href="/a">Another page</a> <a href="/b">One more page</a></aside></main></body>""".stripMargin
    HtmlContentExtractor.extract(html, "http://example.com").content shouldBe "Text."
  }

  it should "keep the content of a page or wrapper whose class names its chrome" in {
    val pages = Seq(
      """<html><body class="page menu"><p>Lunch is at noon.</p></body></html>""",
      """<html class="nav"><body><main><p>Lunch is at noon.</p></main></body></html>""",
      """<body><div class="layout sidebar"><main><p>Lunch is at noon.</p></main></div></body>""",
      """<body><main class="ad"><p>Lunch is at noon.</p></main></body>"""
    )
    pages.foreach { html =>
      withClue(html)(HtmlContentExtractor.extract(html, "http://example.com").content shouldBe "Lunch is at noon.")
    }
  }

  it should "still remove chrome named by a class" in {
    val html =
      """<body><div class="header">Logo</div><div class="sidebar"><article>Teaser</article></div>
        |<div class="menu">Home</div><p>Text.</p><div class="ad">Buy</div></body>""".stripMargin
    HtmlContentExtractor.extract(html, "http://example.com").content shouldBe "Text."
  }

  it should "keep an article's title in an element of class header" in {
    val html = """<article><div class="header"><h1>Release 2.0</h1></div><p>Body.</p></article>"""
    HtmlContentExtractor.extract(html, "http://example.com").content shouldBe "Release 2.0\n\nBody."
  }

  it should "remove iframe elements" in {
    val html   = """<html><body><iframe src="http://example.com/ad"></iframe><p>Content</p></body></html>"""
    val result = HtmlContentExtractor.extract(html, "http://example.com")
    (result.content should not).include("iframe")
  }

  // =========================================================================
  // Content extraction - structure preservation
  // =========================================================================

  it should "preserve heading structure" in {
    val html = "<html><body><main><h2>Section 1</h2><p>Text 1</p><h3>Subsection</h3><p>Text 2</p></main></body></html>"
    val result = HtmlContentExtractor.extract(html, "http://example.com")
    result.content should include("Section 1")
    result.content should include("Text 1")
    result.content should include("Subsection")
  }

  it should "format list items with bullet points" in {
    val html   = "<html><body><main><ul><li>Item 1</li><li>Item 2</li></ul></main></body></html>"
    val result = HtmlContentExtractor.extract(html, "http://example.com")
    result.content should include("Item 1")
    result.content should include("Item 2")
  }

  it should "format code blocks" in {
    val html   = "<html><body><main><pre>code here</pre></main></body></html>"
    val result = HtmlContentExtractor.extract(html, "http://example.com")
    result.content should include("code here")
  }

  it should "format blockquotes" in {
    val html   = "<html><body><main><blockquote>A wise quote</blockquote></main></body></html>"
    val result = HtmlContentExtractor.extract(html, "http://example.com")
    result.content should include("A wise quote")
  }

  it should "format table content" in {
    val html =
      """<html><body><main><table>
        |<tr><th>Name</th><th>Value</th></tr>
        |<tr><td>Foo</td><td>Bar</td></tr>
        |</table></main></body></html>""".stripMargin
    val result = HtmlContentExtractor.extract(html, "http://example.com")
    result.content should include("Name")
    result.content should include("Foo")
    result.content should include("Bar")
  }

  // =========================================================================
  // Main content detection
  // =========================================================================

  it should "prefer <main> element for content" in {
    val html =
      """<html><body>
        |<div>Sidebar content</div>
        |<main><p>Main content here</p></main>
        |</body></html>""".stripMargin
    val result = HtmlContentExtractor.extract(html, "http://example.com")
    result.content should include("Main content here")
  }

  it should "prefer <article> element when no <main>" in {
    val html =
      """<html><body>
        |<div>Sidebar</div>
        |<article><p>Article content</p></article>
        |</body></html>""".stripMargin
    val result = HtmlContentExtractor.extract(html, "http://example.com")
    result.content should include("Article content")
  }

  it should "fall back to body when no main content container found" in {
    val html   = "<html><body><p>Body content</p></body></html>"
    val result = HtmlContentExtractor.extract(html, "http://example.com")
    result.content should include("Body content")
  }

  // =========================================================================
  // Link extraction
  // =========================================================================

  it should "extract absolute HTTP links" in {
    val html =
      """<html><body>
        |<a href="http://example.com/page1">Link 1</a>
        |<a href="https://example.com/page2">Link 2</a>
        |</body></html>""".stripMargin
    val result = HtmlContentExtractor.extract(html, "http://example.com")
    result.links should contain("http://example.com/page1")
    result.links should contain("https://example.com/page2")
  }

  it should "resolve relative links against base URL" in {
    val html   = """<html><body><a href="/about">About</a></body></html>"""
    val result = HtmlContentExtractor.extract(html, "http://example.com")
    result.links should contain("http://example.com/about")
  }

  it should "exclude non-HTTP links" in {
    val html =
      """<html><body>
        |<a href="mailto:test@example.com">Email</a>
        |<a href="javascript:void(0)">JS</a>
        |<a href="ftp://files.example.com">FTP</a>
        |<a href="http://example.com/valid">Valid</a>
        |</body></html>""".stripMargin
    val result = HtmlContentExtractor.extract(html, "http://example.com")
    result.links should contain only "http://example.com/valid"
  }

  it should "deduplicate links" in {
    val html =
      """<html><body>
        |<a href="http://example.com/page">Link 1</a>
        |<a href="http://example.com/page">Link 2</a>
        |</body></html>""".stripMargin
    val result = HtmlContentExtractor.extract(html, "http://example.com")
    result.links should have size 1
  }

  it should "exclude links without href attribute" in {
    val html   = """<html><body><a>No href at all</a><p>Content</p></body></html>"""
    val result = HtmlContentExtractor.extract(html, "http://example.com")
    result.links shouldBe empty
  }

  // =========================================================================
  // extractLinksOnly
  // =========================================================================

  "HtmlContentExtractor.extractLinksOnly" should "return just the links" in {
    val html  = """<html><body><a href="http://example.com/page">Link</a></body></html>"""
    val links = HtmlContentExtractor.extractLinksOnly(html, "http://example.com")
    links should contain("http://example.com/page")
  }

  // =========================================================================
  // Edge cases
  // =========================================================================

  it should "handle empty HTML gracefully" in {
    val result = HtmlContentExtractor.extract("", "http://example.com")
    result.title shouldBe ""
    result.links shouldBe empty
  }

  it should "handle malformed HTML" in {
    val html   = "<html><body><p>Unclosed paragraph<div>Mixed up"
    val result = HtmlContentExtractor.extract(html, "http://example.com")
    result.content should include("Unclosed paragraph")
  }

  it should "handle noscript elements" in {
    val html   = "<html><body><noscript>JS disabled</noscript><p>Content</p></body></html>"
    val result = HtmlContentExtractor.extract(html, "http://example.com")
    (result.content should not).include("JS disabled")
  }

  it should "collapse excessive whitespace" in {
    val html   = "<html><body><main><p>Hello     world</p></main></body></html>"
    val result = HtmlContentExtractor.extract(html, "http://example.com")
    (result.content should not).include("     ")
  }

  // Merged in from the second `HtmlContentExtractorSpec` that used to sit in
  // `org.llm4s.rag.loader`: two suites of the same name for the same object, in
  // different packages. Cases already covered above were dropped, not re-asserted.

  "HtmlContentExtractor.extract" should "extract title from title tag" in {
    val html = """
      |<html>
      |<head><title>Page Title</title></head>
      |<body><p>Content</p></body>
      |</html>
      |""".stripMargin

    val result = HtmlContentExtractor.extract(html, "http://example.com/page")
    result.title shouldBe "Page Title"
  }

  it should "fall back to h1 if no title tag" in {
    val html = """
      |<html>
      |<head></head>
      |<body><h1>Heading Title</h1><p>Content</p></body>
      |</html>
      |""".stripMargin

    val result = HtmlContentExtractor.extract(html, "http://example.com/page")
    result.title shouldBe "Heading Title"
  }

  it should "extract meta description" in {
    val html = """
      |<html>
      |<head>
      |  <title>Title</title>
      |  <meta name="description" content="This is the description">
      |</head>
      |<body><p>Content</p></body>
      |</html>
      |""".stripMargin

    val result = HtmlContentExtractor.extract(html, "http://example.com/page")
    result.description shouldBe Some("This is the description")
  }

  it should "extract og:description as fallback" in {
    val html = """
      |<html>
      |<head>
      |  <title>Title</title>
      |  <meta property="og:description" content="OG Description">
      |</head>
      |<body><p>Content</p></body>
      |</html>
      |""".stripMargin

    val result = HtmlContentExtractor.extract(html, "http://example.com/page")
    result.description shouldBe Some("OG Description")
  }

  it should "extract links from anchor tags" in {
    val html = """
      |<html>
      |<body>
      |  <a href="/relative">Relative</a>
      |  <a href="http://example.com/absolute">Absolute</a>
      |  <a href="https://other.com/page">External</a>
      |</body>
      |</html>
      |""".stripMargin

    val result = HtmlContentExtractor.extract(html, "http://example.com/page")
    result.links should contain("http://example.com/relative")
    result.links should contain("http://example.com/absolute")
    result.links should contain("https://other.com/page")
  }

  it should "filter out non-http links" in {
    val html = """
      |<html>
      |<body>
      |  <a href="mailto:test@example.com">Email</a>
      |  <a href="javascript:void(0)">JavaScript</a>
      |  <a href="ftp://files.example.com">FTP</a>
      |  <a href="http://valid.com">Valid</a>
      |</body>
      |</html>
      |""".stripMargin

    val result = HtmlContentExtractor.extract(html, "http://example.com/page")
    result.links should have size 1
    result.links should contain("http://valid.com")
  }

  it should "remove navigation elements from content" in {
    val html = """
      |<html>
      |<body>
      |  <nav><a href="/home">Home</a><a href="/about">About</a></nav>
      |  <header><h1>Site Header</h1></header>
      |  <main><p>Main content here</p></main>
      |  <footer><p>Copyright 2024</p></footer>
      |</body>
      |</html>
      |""".stripMargin

    val result = HtmlContentExtractor.extract(html, "http://example.com/page")
    result.content should include("Main content here")
    (result.content should not).include("Home")
    (result.content should not).include("About")
    (result.content should not).include("Copyright")
  }

  it should "remove script and style elements" in {
    val html = """
      |<html>
      |<head>
      |  <style>.hidden { display: none; }</style>
      |  <script>alert('hello');</script>
      |</head>
      |<body>
      |  <p>Visible content</p>
      |  <script>console.log('inline');</script>
      |</body>
      |</html>
      |""".stripMargin

    val result = HtmlContentExtractor.extract(html, "http://example.com/page")
    result.content should include("Visible content")
    (result.content should not).include("alert")
    (result.content should not).include("console")
    (result.content should not).include("hidden")
  }

  it should "extract text from main content area" in {
    val html = """
      |<html>
      |<body>
      |  <aside>Sidebar content</aside>
      |  <main>
      |    <article>
      |      <h1>Article Title</h1>
      |      <p>Article paragraph one.</p>
      |      <p>Article paragraph two.</p>
      |    </article>
      |  </main>
      |</body>
      |</html>
      |""".stripMargin

    val result = HtmlContentExtractor.extract(html, "http://example.com/page")
    result.content should include("Article Title")
    result.content should include("Article paragraph one")
    result.content should include("Article paragraph two")
  }

  it should "handle empty HTML" in {
    val result = HtmlContentExtractor.extract("", "http://example.com/page")
    result.title shouldBe ""
    result.content shouldBe ""
    result.links shouldBe empty
  }

  "HtmlContentExtractor.extractLinksOnly" should "extract links without processing content" in {
    val html = """
      |<html>
      |<body>
      |  <a href="http://link1.com">Link 1</a>
      |  <a href="http://link2.com">Link 2</a>
      |</body>
      |</html>
      |""".stripMargin

    val links = HtmlContentExtractor.extractLinksOnly(html, "http://example.com/page")
    links should contain("http://link1.com")
    links should contain("http://link2.com")
  }
}
