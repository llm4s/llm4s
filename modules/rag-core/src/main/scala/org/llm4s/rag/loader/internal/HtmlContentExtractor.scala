package org.llm4s.rag.loader.internal

import org.jsoup.Jsoup
import org.jsoup.nodes.{ Document => JsoupDocument, Element }

import scala.jdk.CollectionConverters._
import scala.util.Try

/**
 * Utility for extracting clean text content and links from HTML.
 *
 * Uses JSoup for parsing and provides:
 * - Title extraction
 * - Main content extraction (removing nav, header, footer, etc.)
 * - Link extraction for crawling
 * - Clean text output suitable for RAG chunking
 */
object HtmlContentExtractor {

  /**
   * Result of extracting content from an HTML page.
   *
   * @param title Page title
   * @param content Clean text content
   * @param links Discovered links on the page
   * @param description Meta description if available
   */
  final case class ExtractionResult(
    title: String,
    content: String,
    links: Seq[String],
    description: Option[String] = None
  )

  // Elements to remove before content extraction
  private val elementsToRemove = Seq(
    "script",
    "style",
    "noscript",
    // markup for a script to use, which a browser never shows
    "template",
    "nav",
    "footer",
    // a form's controls, not the form: some pages put their whole body inside one (#3013)
    "input",
    "select",
    "textarea",
    "iframe",
    "svg",
    "canvas",
    "[role=navigation]",
    "[role=banner]",
    "[role=contentinfo]",
    "[aria-hidden=true]"
  )

  // Class names a page gives its chrome. A name says less than a tag does: one that holds the main content is kept.
  private val chromeClasses = Seq(
    ".nav",
    ".navigation",
    ".header",
    ".footer",
    ".sidebar",
    ".menu",
    ".advertisement",
    ".ad",
    ".ads",
    ".cookie-notice",
    ".cookie-banner"
  )

  /**
   * Extract content and links from HTML.
   *
   * @param html Raw HTML content
   * @param baseUrl Base URL for resolving relative links
   * @return ExtractionResult with title, content, and links
   */
  def extract(html: String, baseUrl: String): ExtractionResult = {
    val doc = Jsoup.parse(html, baseUrl)

    // Extract metadata before removing elements
    val title       = extractTitle(doc)
    val description = extractDescription(doc)
    val links       = extractLinks(doc, baseUrl)

    // Remove non-content elements
    elementsToRemove.foreach(selector => Try(doc.select(selector).remove()).fold(_ => (), _ => ()))
    // A page's own header, never an article's: an <article><header> holds the article's title (#3013), as does an
    // <article><div class="header">.
    removeUnless(doc, "header")(insideContent)
    chromeClasses.foreach { selector =>
      removeUnless(doc, selector)(e => holdsMainContent(e) || (selector == ".header" && insideContent(e)))
    }
    removeUnless(doc, "aside")(isCallout)
    // An accordion's heading is a button: <h3><button>How do I get a refund?</button></h3> is the section's title. A
    // button beside a heading's text is a control (<h2>Install <button>Copy link</button></h2>): one is kept only when
    // it holds the whole heading.
    // Found from the headings, so that each heading's text is read once however many buttons it holds.
    val wholeHeadings = doc
      .select("h1, h2, h3, h4, h5, h6, summary")
      .asScala
      .flatMap(h => h.select("button").asScala.find(_.hasText).filter(_.text().trim == h.text().trim))
      .toSet
    removeUnless(doc, "button")(wholeHeadings.contains)

    // Extract clean text content
    val content = extractContent(doc)

    ExtractionResult(
      title = title,
      content = content,
      links = links,
      description = description
    )
  }

  private def removeUnless(doc: JsoupDocument, selector: String)(keep: Element => Boolean): Unit =
    doc.select(selector).asScala.filterNot(keep).foreach(_.remove())

  /** Inside an `<article>` or the main content, marked as `<main>` or `role="main"` as [[holdsMainContent]] reads it. */
  private def insideContent(element: Element): Boolean =
    element.parents().asScala.exists(p => p.tagName == "article" || p.tagName == "main" || p.attr("role") == "main")

  /** The page itself, or a wrapper around its main content: `<body class="menu">` is not a menu. */
  private def holdsMainContent(element: Element): Boolean =
    element.tagName == "html" || element.tagName == "body" ||
      element.tagName == "main" || element.selectFirst("main, [role=main]") != null

  /**
   * An aside in the content, as documentation sites mark a note or a warning. One that is mostly links is a table of
   * contents or a list of related pages.
   */
  private def isCallout(aside: Element): Boolean = {
    val linked = aside.select("a").asScala.map(_.text().length).sum
    insideContent(aside) && linked * 2 <= aside.text().length
  }

  /**
   * Extract just the links from HTML (faster if only links needed).
   *
   * @param html Raw HTML content
   * @param baseUrl Base URL for resolving relative links
   * @return Sequence of absolute URLs
   */
  def extractLinksOnly(html: String, baseUrl: String): Seq[String] = {
    val doc = Jsoup.parse(html, baseUrl)
    extractLinks(doc, baseUrl)
  }

  /**
   * Extract page title.
   */
  private def extractTitle(doc: JsoupDocument): String = {
    // Try <title> first
    val titleTag = doc.title()
    if (titleTag.nonEmpty) return titleTag

    // Fall back to first <h1>
    val h1 = Option(doc.select("h1").first())
    if (h1.isDefined) return h1.get.text()

    // Fall back to og:title
    val ogTitle = doc.select("meta[property=og:title]").attr("content")
    if (ogTitle.nonEmpty) return ogTitle

    ""
  }

  /**
   * Extract meta description.
   */
  private def extractDescription(doc: JsoupDocument): Option[String] = {
    val desc = doc.select("meta[name=description]").attr("content")
    if (desc.nonEmpty) Some(desc)
    else {
      val ogDesc = doc.select("meta[property=og:description]").attr("content")
      if (ogDesc.nonEmpty) Some(ogDesc) else None
    }
  }

  /**
   * Extract all links from the document.
   */
  private def extractLinks(doc: JsoupDocument, @annotation.unused baseUrl: String): Seq[String] =
    doc
      .select("a[href]")
      .asScala
      .map(_.attr("abs:href"))
      .filter(_.nonEmpty)
      .filter(link => link.startsWith("http://") || link.startsWith("https://"))
      .toSeq
      .distinct

  /**
   * Extract clean text content from the document.
   */
  private def extractContent(doc: JsoupDocument): String = {
    // Try to find main content area
    val mainContent = findMainContent(doc)

    Option(mainContent).orElse(Option(doc.body())).fold("")(new HtmlTextFormatter().format)
  }

  /**
   * Find the main content area of a page.
   */
  private def findMainContent(doc: JsoupDocument): Element = {
    // Priority order for main content containers
    val selectors = Seq(
      "main",
      "article",
      "[role=main]",
      ".main-content",
      ".content",
      "#content",
      "#main",
      ".post-content",
      ".entry-content"
    )

    selectors.iterator
      .map(doc.select)
      .find(_.size() == 1)
      .map(_.first())
      .orNull
  }
}
