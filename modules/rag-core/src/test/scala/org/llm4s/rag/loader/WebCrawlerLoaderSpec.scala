package org.llm4s.rag.loader

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration.*
import org.scalatest.BeforeAndAfterEach
import org.llm4s.rag.loader.internal.{ GlobPatternMatcher, RobotsTxtParser }

class WebCrawlerLoaderSpec extends AnyFlatSpec with Matchers with BeforeAndAfterEach {

  override def afterEach(): Unit = {
    GlobPatternMatcher.clearCache()
    RobotsTxtParser.clearCache()
  }

  // ==========================================================================
  // Creation
  // ==========================================================================

  "WebCrawlerLoader" should "be created with a single seed URL" in {
    val loader = WebCrawlerLoader("http://example.com")

    loader.seedUrls shouldBe Seq("http://example.com")
    loader.description should include("1 seeds")
  }

  it should "be created with multiple seed URLs" in {
    val loader = WebCrawlerLoader("http://a.com", "http://b.com", "http://c.com")

    loader.seedUrls should have size 3
    loader.description should include("3 seeds")
  }

  // ==========================================================================
  // Fluent Configuration
  // ==========================================================================

  it should "support fluent configuration" in {
    val loader = WebCrawlerLoader("http://example.com")
      .withMaxDepth(5)
      .withMaxPages(500)
      .withDelay(1000.millis)
      .withRobotsTxt(false)
      .withSameDomainOnly(false)
      .withFollowPatterns("example.com/docs/*")
      .withExcludePatterns("example.com/archive/*")

    loader.config.maxDepth shouldBe 5
    loader.config.maxPages shouldBe 500
    loader.config.delay shouldBe 1000.millis
    loader.config.respectRobotsTxt shouldBe false
    loader.config.sameDomainOnly shouldBe false
    loader.config.followPatterns shouldBe Seq("example.com/docs/*")
    loader.config.excludePatterns shouldBe Seq("example.com/archive/*")
  }

  it should "add metadata to documents" in {
    val loader = WebCrawlerLoader("http://example.com")
      .withMetadata(Map("source" -> "test", "category" -> "docs"))

    loader.metadata shouldBe Map("source" -> "test", "category" -> "docs")
  }

  it should "add seed URLs with withSeed" in {
    val loader = WebCrawlerLoader("http://example.com")
      .withSeed("http://other.com")
      .withSeeds("http://a.com", "http://b.com")

    loader.seedUrls should have size 4
  }

  it should "set timeout" in {
    val loader = WebCrawlerLoader("http://example.com")
      .withTimeout(5000.millis)

    loader.config.timeout shouldBe 5000.millis
  }

  it should "set query params inclusion" in {
    val loader = WebCrawlerLoader("http://example.com")
      .withQueryParams(true)

    loader.config.includeQueryParams shouldBe true
  }

  it should "set max queue size" in {
    val loader = WebCrawlerLoader("http://example.com")
      .withMaxQueueSize(500)

    loader.config.maxQueueSize shouldBe 500
  }

  // ==========================================================================
  // estimatedCount and description
  // ==========================================================================

  it should "report estimatedCount as None" in {
    val loader = WebCrawlerLoader("http://example.com")
    loader.estimatedCount shouldBe None
  }

  it should "have a descriptive description" in {
    val loader = WebCrawlerLoader("http://example.com")
      .withMaxDepth(5)

    loader.description should include("WebCrawlerLoader")
    loader.description should include("1 seeds")
    loader.description should include("depth=5")
  }

  // ==========================================================================
  // Factory Methods
  // ==========================================================================

  "WebCrawlerLoader.forDocs" should "use polite configuration" in {
    val loader = WebCrawlerLoader.forDocs("http://docs.example.com")

    loader.config.maxDepth shouldBe 2
    loader.config.maxPages shouldBe 100
    loader.config.delay shouldBe 1000.millis
    loader.config.respectRobotsTxt shouldBe true
  }

  "WebCrawlerLoader.singlePage" should "not follow links" in {
    val loader = WebCrawlerLoader.singlePage("http://example.com/page")

    loader.config.maxDepth shouldBe 0
    loader.config.maxPages shouldBe 1
  }

  // ==========================================================================
  // Combinators
  // ==========================================================================

  "WebCrawlerLoader" should "be combinable with other loaders" in {
    val crawlerLoader = WebCrawlerLoader("http://example.com")
    val textLoader    = TextLoader("doc content", "doc-1")

    val combined = crawlerLoader ++ textLoader

    combined shouldBe a[DocumentLoader]
    combined.description should include("Combined")
  }

  it should "support DocumentLoader trait methods" in {
    val loader: DocumentLoader = WebCrawlerLoader("http://example.com")

    loader.estimatedCount shouldBe None
    loader.description should include("WebCrawlerLoader")
  }

  // ==========================================================================
  // SSRF Protection
  // ==========================================================================

  it should "reject blocked URLs before making requests" in {
    val config = CrawlerConfig.singlePage.withRobotsTxt(false)
    val loader = WebCrawlerLoader(Seq("http://169.254.169.254/latest/meta-data/"), config)

    val result = loader.load().next()
    result shouldBe a[LoadResult.Failure]

    result match {
      case LoadResult.Failure(_, error, _, _) =>
        error.message should include("blocked range")
      case _ => fail("Expected a failure for blocked URL")
    }
  }

  it should "not name the document a failed fetch is about, as the pages below it went uncrawled" in {
    // An unnamed failure makes RAG.sync skip its deletion pass, instead of deleting the pages
    // this crawl never reached because their parent failed.
    val config = CrawlerConfig.singlePage.withRobotsTxt(false)
    val loader = WebCrawlerLoader(Seq("http://169.254.169.254/latest/meta-data/"), config)

    loader.load().next().asInstanceOf[LoadResult.Failure].documentId shouldBe None
  }

  // ==========================================================================
  // CrawlerConfig presets
  // ==========================================================================

  "CrawlerConfig.default" should "have standard defaults" in {
    val config = CrawlerConfig.default

    config.maxDepth shouldBe 3
    config.maxPages shouldBe 1000
    config.delay shouldBe 500.millis
    config.respectRobotsTxt shouldBe true
    config.sameDomainOnly shouldBe true
    config.maxQueueSize shouldBe 10000
    config.includeQueryParams shouldBe false
  }

  "CrawlerConfig.fast" should "use aggressive settings" in {
    val config = CrawlerConfig.fast

    config.maxDepth shouldBe 5
    config.maxPages shouldBe 5000
    config.delay shouldBe 100.millis
  }

  "CrawlerConfig" should "support fluent user agent configuration" in {
    val config = CrawlerConfig.default
      .withUserAgent("MyBot/2.0")

    config.userAgent shouldBe "MyBot/2.0"
  }

  it should "support fluent content types configuration" in {
    val config = CrawlerConfig.default
      .withContentTypes(Set("text/html"))

    config.acceptContentTypes shouldBe Set("text/html")
  }

  it should "produce an empty result iterator when no seed URLs are provided" in {
    val loader = WebCrawlerLoader(Seq.empty)

    loader.seedUrls shouldBe Seq.empty
    loader.load().toList shouldBe empty
  }

  // ==========================================================================
  // delayBeforeFetch
  // ==========================================================================

  "delayBeforeFetch" should "skip the delay on the first request regardless of configured delay" in {
    WebCrawlerLoader.delayBeforeFetch(
      configDelay = 1000.millis,
      robotsCrawlDelay = None,
      isFirstRequest = true
    ) shouldBe None
  }

  it should "use the configured delay when robots.txt sets none" in {
    WebCrawlerLoader.delayBeforeFetch(
      configDelay = 1000.millis,
      robotsCrawlDelay = None,
      isFirstRequest = false
    ) shouldBe Some(1000.millis)
  }

  it should "use the robots.txt crawl-delay when it is longer than the configured delay" in {
    WebCrawlerLoader.delayBeforeFetch(
      configDelay = 500.millis,
      robotsCrawlDelay = Some(2.seconds),
      isFirstRequest = false
    ) shouldBe Some(2000.millis)
  }

  it should "use the configured delay when it is longer than the robots.txt crawl-delay" in {
    WebCrawlerLoader.delayBeforeFetch(
      configDelay = 3000.millis,
      robotsCrawlDelay = Some(1.seconds),
      isFirstRequest = false
    ) shouldBe Some(3000.millis)
  }

  it should "skip the delay when both the configured delay and robots.txt crawl-delay are zero" in {
    WebCrawlerLoader.delayBeforeFetch(
      configDelay = 0.millis,
      robotsCrawlDelay = None,
      isFirstRequest = false
    ) shouldBe None
  }

  // ==========================================================================
  // URL policy (#2724)
  // ==========================================================================

  import LoopbackHttpServer.*

  private def noDelay = CrawlerConfig().withDelay(Duration.Zero).withSameDomainOnly(false)

  "WebCrawlerLoader with a UrlPolicy" should "crawl allowed links and request nothing from a host outside the allow-list" in {
    withServer("/x" -> html("<html><body>secret</body></html>")) { other =>
      val seed = html(
        s"""<html><head><title>Seed</title></head><body><p>seed page</p>
           |<a href="/child">child</a><a href="${other.url("other.test")}/x">other</a></body></html>""".stripMargin
      )
      withServer(
        "/"           -> seed,
        "/child"      -> html("<html><body><p>child page</p></body></html>"),
        "/robots.txt" -> Reply(200, "User-agent: *\nAllow: /\n")
      ) { site =>
        val policy  = loopbackPolicy.withResolver(fakeDns("site.test", "other.test")).withAllowedHosts(Set("site.test"))
        val results = WebCrawlerLoader(Seq(s"${site.url("site.test")}/"), noDelay.withUrlPolicy(policy)).load().toList

        results.collect { case LoadResult.Success(doc) => doc.content }.mkString should include("child page")
        results.collect { case f: LoadResult.Failure => f.error.message }.mkString should include(
          "not in the allowed hosts"
        )
        other.requests shouldBe empty // neither the page nor its robots.txt
        site.requests.flatMap(_.host).distinct shouldBe Seq(s"site.test:${site.port}")
        (site.paths should contain).allOf("/robots.txt", "/", "/child")
      }
    }
  }

  it should "not fetch robots.txt for a link the policy refuses" in {
    withServer("/robots.txt" -> Reply(200, "User-agent: *\nDisallow: /\n")) { internal =>
      val loader = WebCrawlerLoader(Seq(s"${internal.baseUrl}/page"), noDelay)
      loader.load().next() shouldBe a[LoadResult.Failure]
      internal.requests shouldBe empty
    }
  }

  it should "skip a page that is not HTML, and fail a redirect the policy refuses" in {
    withServer(
      "/data" -> Reply(200, "{}", Map("Content-Type" -> "application/json")),
      "/r"    -> redirect("http://169.254.169.254/")
    ) { site =>
      val config = noDelay.withRobotsTxt(false).withUrlPolicy(loopbackPolicy)
      WebCrawlerLoader(Seq(s"${site.baseUrl}/data"), config).load().next() shouldBe a[LoadResult.Skipped]
      WebCrawlerLoader(Seq(s"${site.baseUrl}/r"), config).load().next() match {
        case f: LoadResult.Failure => f.error.message should include("Redirect blocked by SSRF protection")
        case other                 => fail(s"expected a failure, got $other")
      }
      WebCrawlerLoader(Seq(s"${site.baseUrl}/missing"), config).load().next() match {
        case f: LoadResult.Failure => f.error.message should startWith("HTTP 404")
        case other                 => fail(s"expected a failure, got $other")
      }
    }
  }

  it should "crawl a page whose Content-Type has no media type, as one with an empty Content-Type (#3936)" in {
    withServer(
      "/semi"  -> Reply(200, "<html><body>semi</body></html>", Map("Content-Type" -> ";")),
      "/empty" -> Reply(200, "<html><body>empty</body></html>", Map("Content-Type" -> "")),
      "/json"  -> Reply(200, "{}", Map("Content-Type" -> "application/json; charset=utf-8"))
    ) { site =>
      val config              = noDelay.withRobotsTxt(false).withUrlPolicy(loopbackPolicy)
      def first(path: String) = WebCrawlerLoader(Seq(s"${site.baseUrl}$path"), config).load().next()
      first("/semi") shouldBe a[LoadResult.Success]
      first("/empty") shouldBe a[LoadResult.Success]
      first("/json") shouldBe a[LoadResult.Skipped]
    }
  }

  it should "record Last-Modified as epoch milliseconds, as UrlLoader does, and leave out a date it cannot read (#4284)" in {
    def page(lastModified: String) =
      Reply(200, "<html><body>page</body></html>", Map("Content-Type" -> "text/html", "Last-Modified" -> lastModified))
    withServer(
      "/dated"  -> page("Wed, 21 Oct 2015 07:28:00 GMT"),
      "/odd"    -> page("yesterday"),
      "/epoch"  -> page("Thu, 01 Jan 1970 00:00:00 GMT"),
      "/absent" -> html("<html><body>page</body></html>")
    ) { site =>
      val config = noDelay.withRobotsTxt(false).withUrlPolicy(loopbackPolicy)
      def lastModified(results: Iterator[LoadResult]) =
        results.next().asInstanceOf[LoadResult.Success].document.metadata.get("lastModified")

      Seq("/dated", "/odd", "/epoch", "/absent").map { path =>
        val url     = s"${site.baseUrl}$path"
        val crawled = lastModified(WebCrawlerLoader(Seq(url), config).load())
        crawled shouldBe lastModified(UrlLoader(url).withUrlPolicy(loopbackPolicy).load())
        crawled
      } shouldBe Seq(Some("1445412480000"), None, None, None)
    }
  }

  it should "carry the policy through withUrlPolicy" in {
    WebCrawlerLoader("https://example.com").withUrlPolicy(loopbackPolicy).config.urlPolicy shouldBe loopbackPolicy
  }

  // ==========================================================================
  // robots.txt (#2999)
  // ==========================================================================

  "WebCrawlerLoader and robots.txt" should "match a rule against the page's query string" in {
    withServer(
      "/robots.txt" -> Reply(200, "User-agent: *\n# no sessions\nDisallow: /*?\n"),
      "/page"       -> html("<html><body><p>page</p></body></html>")
    ) { site =>
      val config = noDelay.withUrlPolicy(loopbackPolicy).withQueryParams(true)
      WebCrawlerLoader(Seq(s"${site.baseUrl}/page?session=1"), config).load().next() shouldBe a[LoadResult.Skipped]
      WebCrawlerLoader(Seq(s"${site.baseUrl}/page"), config).load().next() shouldBe a[LoadResult.Success]
      site.paths should not contain "/page?session=1"
    }
  }

  it should "fail a page, without fetching it, while robots.txt answers a server error" in {
    withServer(
      "/robots.txt" -> Reply(503, "unavailable"),
      "/page"       -> html("<html><body><p>page</p></body></html>")
    ) { site =>
      val config = noDelay.withUrlPolicy(loopbackPolicy)
      WebCrawlerLoader(Seq(s"${site.baseUrl}/page"), config).load().next() match {
        // A failure naming no document, so RAG.sync deletes nothing while robots.txt is unreachable
        case f: LoadResult.Failure =>
          f.documentId shouldBe None
          f.error.message should include("robots.txt")
        case other => fail(s"expected a failure, got $other")
      }
      site.paths should not contain "/page"
    }
  }

  it should "crawl everything when robots.txt is missing" in {
    withServer("/page" -> html("<html><body><p>page</p></body></html>")) { site =>
      val config = noDelay.withUrlPolicy(loopbackPolicy)
      WebCrawlerLoader(Seq(s"${site.baseUrl}/page"), config).load().next() shouldBe a[LoadResult.Success]
    }
  }

  /** Crawls a page linking to `link` on a site that disallows `/private/` and every query. */
  private def crawlLinkTo(link: String, config: CrawlerConfig = noDelay)(routes: (String, Reply)*): Seq[LoadResult] =
    withServer(
      Seq(
        "/robots.txt" -> Reply(200, "User-agent: *\nDisallow: /private/\nDisallow: /*?\n"),
        "/"           -> html(s"<html><body><p>home</p><a href='$link'>link</a></body></html>")
      ) ++ routes*
    )(site => WebCrawlerLoader(Seq(s"${site.baseUrl}/"), config.withUrlPolicy(loopbackPolicy)).load().toList)

  private def contents(results: Seq[LoadResult]): String =
    results.collect { case LoadResult.Success(doc) => doc.content }.mkString(" ")

  it should "skip a same-host redirect to a disallowed page, and not follow its links (#4431)" in {
    val results = crawlLinkTo("/go")(
      "/go"           -> redirect("/private/page"),
      "/private/page" -> html("<html><body><p>secret</p><a href='/below'>below</a></body></html>"),
      "/below"        -> html("<html><body><p>linked from secret</p></body></html>")
    )
    (contents(results) should not).include("secret")
    results.collect { case s: LoadResult.Skipped => s.reason }.mkString should include("blocked by robots.txt")
  }

  it should "skip a trailing-slash redirect into a disallowed directory (#4431)" in {
    val results = crawlLinkTo("/private")(
      "/private"  -> redirect("/private/", status = 301),
      "/private/" -> html("<html><body><p>secret</p></body></html>")
    )
    (contents(results) should not).include("secret")
    results.collect { case s: LoadResult.Skipped => s.reason }.mkString should include("blocked by robots.txt")
  }

  it should "match a redirect target's query against the rules (#4431)" in {
    val results = crawlLinkTo("/page")(
      "/page"  -> redirect("/other?session=1"),
      "/other" -> html("<html><body><p>secret</p></body></html>")
    )
    (contents(results) should not).include("secret")
  }

  it should "load a same-host redirect to an allowed page, or to any page with robots.txt off (#4431)" in {
    val page = html("<html><body><p>target page</p></body></html>")
    contents(crawlLinkTo("/go")("/go" -> redirect("/open"), "/open" -> page)) should include("target page")
    contents(
      crawlLinkTo("/go", noDelay.withRobotsTxt(false))("/go" -> redirect("/private/page"), "/private/page" -> page)
    ) should include("target page")
  }

  "delayBeforeFetch" should "cap a robots.txt crawl-delay at the configured maximum" in {
    WebCrawlerLoader.delayBeforeFetch(
      configDelay = 500.millis,
      robotsCrawlDelay = Some(99999999.seconds),
      isFirstRequest = false,
      maxCrawlDelay = 60.seconds
    ) shouldBe Some(60.seconds)
  }

  it should "keep a configured delay longer than the crawl-delay cap" in {
    WebCrawlerLoader.delayBeforeFetch(
      configDelay = 90.seconds,
      robotsCrawlDelay = Some(99999999.seconds),
      isFirstRequest = false,
      maxCrawlDelay = 60.seconds
    ) shouldBe Some(90.seconds)
  }

  "CrawlerConfig.maxCrawlDelay" should "default to 60 seconds and be settable" in {
    CrawlerConfig().maxCrawlDelay shouldBe 60.seconds
    CrawlerConfig().withMaxCrawlDelay(5.seconds).maxCrawlDelay shouldBe 5.seconds
  }

  "WebCrawlerLoader on a host name with an underscore" should "crawl the seed and its links, and apply robots.txt (#4200)" in {
    val seed = html(
      """<html><body><p>seed page</p><a href="/child">child</a><a href="/private/x">private</a></body></html>"""
    )
    withServer(
      "/"           -> seed,
      "/child"      -> html("<html><body><p>child page</p></body></html>"),
      "/private/x"  -> html("<html><body><p>private page</p></body></html>"),
      "/robots.txt" -> Reply(200, "User-agent: *\nDisallow: /private/\n")
    ) { site =>
      // same-domain crawling stays on, so the links are followed only if the seed's own domain is read
      val config =
        CrawlerConfig().withDelay(Duration.Zero).withUrlPolicy(loopbackPolicy.withResolver(fakeDns("docs_site")))
      val results = WebCrawlerLoader(Seq(s"${site.url("docs_site")}/"), config).load().toList

      val pages = results.collect { case LoadResult.Success(doc) => doc.content }.mkString("\n")
      pages should include("seed page")
      pages should include("child page")
      (pages should not).include("private page")
      site.requests.flatMap(_.host).distinct shouldBe Seq(s"docs_site:${site.port}")
      (site.paths should contain).allOf("/robots.txt", "/", "/child")
      site.paths should not contain "/private/x"
    }
  }
}
