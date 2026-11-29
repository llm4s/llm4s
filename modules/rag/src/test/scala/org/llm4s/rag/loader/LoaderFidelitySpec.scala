package org.llm4s.rag.loader

import com.sun.net.httpserver.{ HttpExchange, HttpServer }
import org.llm4s.extract.TikaDocumentExtractor
import org.llm4s.rag.loader.internal.{ GlobPatternMatcher, HtmlContentExtractor, PinnedHttpClient, TextDecoding }
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.io.ByteArrayOutputStream
import java.net.{ InetAddress, InetSocketAddress }
import java.nio.charset.StandardCharsets
import scala.concurrent.duration.*

/**
 * #3011, #3012 and #3013: crawler patterns and redirects, bounded responses and deadlines, and extraction that keeps
 * structure, tables and the declared charset.
 */
class LoaderFidelitySpec extends AnyFlatSpec with Matchers with EitherValues {
  import LoopbackHttpServer.*

  private def noDelay = CrawlerConfig().withDelay(Duration.Zero).withRobotsTxt(false).withUrlPolicy(loopbackPolicy)

  "A crawl pattern without a scheme" should "match the URL's host and path, with ** across segments (#3011)" in {
    GlobPatternMatcher.matchesAnyUrl("https://docs.example.com/guide", Seq("docs.example.com/*")) shouldBe true
    GlobPatternMatcher.matchesAnyUrl("https://docs.example.com/guide/install", Seq("docs.example.com/*")) shouldBe
      false
    GlobPatternMatcher.matchesAnyUrl("https://docs.example.com/guide/install", Seq("docs.example.com/**")) shouldBe
      true
    GlobPatternMatcher.matchesAnyUrl("https://example.com/archive/2019/a", Seq("**/archive/**")) shouldBe true
    GlobPatternMatcher.matchesAnyUrl("https://example.com/a", Seq("https://example.com/*")) shouldBe true
  }

  "WebCrawlerLoader" should "follow links with the guide's patterns, and resolve them against a redirect's target" in {
    withServer(
      "/" -> html("""<html><body><p>home</p><a href="/docs">docs</a><a href="/archive/old">old</a></body></html>"""),
      "/docs"         -> Reply(301, "", Map("Location" -> "/docs/")),
      "/docs/"        -> html("""<html><body><p>docs index</p><a href="install">install</a></body></html>"""),
      "/docs/install" -> html("<html><body><p>install page</p></body></html>"),
      "/archive/old"  -> html("<html><body><p>archived</p></body></html>")
    ) { site =>
      val config = noDelay
        .withFollowPatterns(s"127.0.0.1:${site.port}/**")
        .withExcludePatterns("**/archive/**")
        .withSameDomainOnly(false)
      val docs =
        WebCrawlerLoader(Seq(s"${site.baseUrl}/"), config).load().toList.collect { case LoadResult.Success(doc) => doc }
      docs.map(_.content).mkString(" ") should include("install page")
      (docs.map(_.content).mkString(" ") should not).include("archived")
      // the redirected page's links resolve against its target (/docs/), so `install` is /docs/install, not /install
      site.paths should contain("/docs/install")
      site.paths should not contain "/install"
    }
  }

  it should "fail, not skip, a redirect whose target's robots.txt is unreachable, so sync deletes nothing" in {
    given org.llm4s.model.ModelRegistryService = org.llm4s.model.ModelRegistryTestSupport.defaultService()
    withServer("/robots.txt" -> Reply(503, "down", Map.empty), "/page" -> html("<p>target page</p>")) { target =>
      withServer("/" -> redirect(s"${target.url("b.test")}/page")) { seed =>
        val config = CrawlerConfig()
          .withDelay(Duration.Zero)
          .withRobotsTxt(true)
          .withSameDomainOnly(false)
          .withUrlPolicy(loopbackPolicy.withResolver(fakeDns("a.test", "b.test")))
        val crawler = WebCrawlerLoader(Seq(s"${seed.url("a.test")}/"), config)
        val results = crawler.load().toList
        results.collect { case f: LoadResult.Failure => f }.map(_.documentId) shouldBe Seq(None)
        results.collect { case s: LoadResult.Skipped => s } shouldBe empty

        // a page indexed by an earlier crawl is kept: the crawl is incomplete, so sync deletes nothing
        val provider = new org.llm4s.llmconnect.provider.EmbeddingProvider {
          def embed(r: org.llm4s.llmconnect.model.EmbeddingRequest) =
            Right(org.llm4s.llmconnect.model.EmbeddingResponse(r.input.map(_ => Seq(1.0, 0.5, 0.25))))
        }
        val rag = org.llm4s.rag.RAG
          .buildWithClient(org.llm4s.rag.RAGConfig.default, org.llm4s.llmconnect.EmbeddingClient(provider))
          .value
        val earlier = new DocumentLoader {
          def load(): Iterator[LoadResult] =
            Iterator(LoadResult.Success(Document(s"${target.url("b.test")}/page", "old")))
          def description: String = "earlier crawl"
        }
        rag.sync(earlier).value.added shouldBe 1
        val stats = rag.sync(crawler).value
        stats.deleted shouldBe 0
        rag.documentCount shouldBe 1
        rag.close()
      }
    }
  }

  /** A server answering `/` with `writer`, for responses LoopbackHttpServer cannot make. */
  private def withRawServer[A](writer: HttpExchange => Unit)(test: String => A): A = {
    val server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress, 0), 0)
    server.createContext("/", ex => writer(ex))
    server.start()
    try test(s"http://127.0.0.1:${server.getAddress.getPort}/")
    finally server.stop(0)
  }

  "PinnedHttpClient" should "refuse a body over the limit before reading it whole (#3012)" in {
    withServer("/big" -> Reply(200, "x" * 5000, Map("Content-Type" -> "text/plain"))) { site =>
      PinnedHttpClient
        .get(s"${site.baseUrl}/big", Seq.empty, 5.seconds, loopbackPolicy, maxResponseBytes = 1000)
        .left
        .value
        .message should include("too large")
      (PinnedHttpClient.get(s"${site.baseUrl}/big", Seq.empty, 5.seconds, loopbackPolicy).value.body should have)
        .length(5000)
    }
  }

  it should "give up on a server that sends a byte now and then, past the whole-request deadline" in {
    withRawServer { ex =>
      ex.getResponseHeaders.add("Content-Type", "text/plain")
      ex.sendResponseHeaders(200, 0)
      val out = ex.getResponseBody
      (1 to 40).foreach(_ => scala.util.Try { out.write('x'); out.flush(); Thread.sleep(100) })
      scala.util.Try(ex.close())
    } { url =>
      val started = System.nanoTime()
      PinnedHttpClient.get(url, Seq.empty, 300.millis, loopbackPolicy).isLeft shouldBe true
      (System.nanoTime() - started).nanos should be < 3.seconds
    }
  }

  it should "not read the body of a Content-Type the caller does not take" in {
    withServer("/zip" -> Reply(200, "PK" * 1000, Map("Content-Type" -> "application/zip"))) { site =>
      val resp = PinnedHttpClient
        .get(s"${site.baseUrl}/zip", Seq.empty, 5.seconds, loopbackPolicy, acceptContentType = _.contains("html"))
        .value
      resp.body shouldBe empty
    }
  }

  "HTML extraction" should "keep headings, paragraphs, list items, table rows and pre text on lines of their own (#3013)" in {
    val html =
      """<html><body><form><main><article><header><h1>Title</h1></header>
        |<div><p>First   paragraph.</p><div><p>Nested paragraph.</p></div></div>
        |<ul><li>one</li><li>two</li></ul>
        |<table><tr><td>a</td><td>b</td></tr><tr><td>c</td><td>d</td></tr></table>
        |<pre>line 1
        |    indented</pre></article></main></form></body></html>""".stripMargin
    val lines = HtmlContentExtractor.extract(html, "https://example.com/").content.linesIterator.toList
    (lines should contain).allOf("Title", "First paragraph.", "Nested paragraph.", "• one", "• two", "a | b", "c | d")
    lines should contain("    indented")
  }

  it should "keep the space between inline elements, and add none around blocks" in {
    HtmlContentExtractor.extract("<p><b>Hello</b> <i>world</i></p>", "https://example.com/").content shouldBe
      "Hello world"
    HtmlContentExtractor
      .extract("<div>\n  <p>One</p>\n  <p>Two</p>\n</div>", "https://example.com/")
      .content
      .linesIterator
      .toList shouldBe List("One", "", "Two")
  }

  "TextDecoding" should "honour a byte-order mark, a Content-Type charset and a meta charset" in {
    TextDecoding.decode(
      Array(0xef, 0xbb, 0xbf).map(_.toByte) ++ "hé".getBytes(StandardCharsets.UTF_8),
      ""
    ) shouldBe "hé"
    TextDecoding.decode("café".getBytes(StandardCharsets.ISO_8859_1), "text/plain; charset=ISO-8859-1") shouldBe "café"
    val page = """<html><head><meta charset="windows-1252"></head><body>caf""".getBytes(StandardCharsets.ISO_8859_1) ++
      Array(0xe9.toByte)
    TextDecoding.decode(page, "text/html") should endWith("café")
  }

  it should "read a meta charset only in HTML, so a UTF-8 Markdown file that mentions one stays UTF-8" in {
    val md = """Set `<meta charset="windows-1252">` in the page head. Then café.""".getBytes(StandardCharsets.UTF_8)
    TextDecoding.decode(md, "text/markdown") should endWith("café.")
    TextDecoding.decode(md, "text/plain") should endWith("café.")
    val page = """<html><head><meta charset="windows-1252"></head><body>caf""".getBytes(StandardCharsets.ISO_8859_1) ++
      Array(0xe9.toByte)
    TextDecoding.decode(page, "text/html; q=1") should endWith("café")
    TextDecoding.decode(page, "") should endWith("café") // no Content-Type, but an HTML document
  }

  "HTML extraction" should "keep a pre inside a list item or a quote whole, with no marker in the output" in {
    def lines(html: String) = HtmlContentExtractor.extract(html, "https://example.com/").content
    val inList              = lines("<ul><li>Run:<pre>first\n    second</pre></li></ul>")
    val inQuote             = lines("<blockquote><p>Run:</p><pre>first\n    second</pre></blockquote>")
    Seq(inList, inQuote).foreach { text =>
      (text should not).include("\u0000")
      (text.linesIterator.toList should contain).allOf("first", "    second")
    }
    inList should include("• Run:")
    (lines("<p>a\u0000pre0\u0000b</p><pre>x</pre>") should not).include("\u0000")
  }

  it should "drop an entity-encoded forged token, whatever its index, and substitute nothing" in {
    def text(html: String) = HtmlContentExtractor.extract(html, "https://example.com/").content
    val huge               = text("<p>a&#xE000;pre2147483648&#xE000;b</p><pre>secret</pre>")
    val small              = text("<p>a&#xE000;pre0&#xE000;b</p><pre>secret</pre>")
    Seq(huge, small).foreach { t =>
      (t should not).include("\uE000")
      t.split("secret", -1).length shouldBe 2 // the real block once, never swapped into the paragraph
    }
    small should include("apre0b")
  }

  "UrlLoader" should "load structured text types as text, not through the parser-less extractor" in {
    val types = Seq(
      "application/ld+json; charset=utf-8" -> """{"@context":"https://schema.org","name":"café"}""",
      "application/rss+xml"                -> """<rss><channel><title>café</title></channel></rss>""",
      "application/atom+xml"               -> """<feed><title>café</title></feed>"""
    )
    types.foreach { (contentType, body) =>
      withServer("/doc" -> Reply(200, body, Map("Content-Type" -> contentType))) { site =>
        UrlLoader(s"${site.baseUrl}/doc").withUrlPolicy(loopbackPolicy).load().next() match {
          case LoadResult.Success(doc) => doc.content should include("café")
          case other                   => fail(s"$contentType: $other")
        }
      }
    }
  }

  "TikaDocumentExtractor" should "read a DOCX table's text, and an HTML file's text rather than its markup" in {
    val out = new ByteArrayOutputStream()
    scala.util.Using.resource(new org.apache.poi.xwpf.usermodel.XWPFDocument()) { doc =>
      doc.createParagraph().createRun().setText("Body text")
      val table = doc.createTable(1, 2)
      table.getRow(0).getCell(0).setText("cell one")
      table.getRow(0).getCell(1).setText("cell two")
      doc.write(out)
    }
    val docx = TikaDocumentExtractor.extract(out.toByteArray, "t.docx").value.text
    docx should include("Body text")
    docx should include("cell one")
    docx should include("cell two")
    docx shouldBe docx.stripTrailing // derived text ends at its last character, as every format's does

    val htmlText = TikaDocumentExtractor
      .extract("<html><body><script>var x=1</script><p>Visible</p></body></html>".getBytes, "p.html", Some("text/html"))
      .value
      .text
    htmlText should include("Visible")
    (htmlText should not).include("var x")
  }
}
