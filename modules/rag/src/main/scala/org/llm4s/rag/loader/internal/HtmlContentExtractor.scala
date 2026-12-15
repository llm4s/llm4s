package org.llm4s.rag.loader.internal

import org.jsoup.Jsoup
import org.jsoup.nodes.{ Document => JsoupDocument, Element, TextNode }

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
    "nav",
    "footer",
    "aside",
    // a form's controls, not the form: some pages put their whole body inside one (#3013)
    "input",
    "select",
    "button",
    "textarea",
    "iframe",
    "svg",
    "canvas",
    "[role=navigation]",
    "[role=banner]",
    "[role=contentinfo]",
    "[aria-hidden=true]",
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
    // a page's own header, never an article's: an <article><header> holds the article's title (#3013)
    doc
      .select("header")
      .asScala
      .filterNot(h => h.parents().asScala.exists(p => p.tagName == "article" || p.tagName == "main"))
      .foreach(_.remove())

    // Extract clean text content
    val content = extractContent(doc)

    ExtractionResult(
      title = title,
      content = content,
      links = links,
      description = description
    )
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

    // The page's own U+E000, removed from the decoded text (Jsoup has already turned `&#xE000;` into one), so the only
    // ones left are the tokens below
    doc.getAllElements.asScala.foreach(_.textNodes().asScala.foreach { node =>
      val whole = node.getWholeText
      if (whole.indexOf('\uE000') >= 0) node.text(whole.replace("\uE000", ""))
    })

    // Get text, preserving its structure
    val pres = scala.collection.mutable.ArrayBuffer.empty[String]
    val text = formatElement(Option(mainContent).getOrElse(doc.body()), pres)

    // Only spaces and tabs are collapsed, within a line: the newlines the formatter wrote are the structure the
    // chunkers split on (#3013). Each `<pre>` is a placeholder token while the text is formatted and normalised, so a
    // list's or a quote's rewriting never reaches it, and its text is put back, as it was, only at the end: a token
    // inside a line (`• <token>`, `> <token>`) becomes that line's text, then the fenced block on lines of its own.
    val normalised = text
      .split("\n", -1)
      .map(_.replaceAll("[ \t\u00a0]+", " ").trim)
      .mkString("\n")
      .replaceAll("\n{3,}", "\n\n")
      .trim
    // the text before a token on its line, the block, then the rest of the line, itself expanded. A token (U+E000, a
    // private-use character String.trim leaves alone) is never output, and only an index this extraction issued is
    // replaced; anything else matching the pattern is dropped
    def expand(line: String): Seq[String] =
      PreToken.findFirstMatchIn(line) match {
        case None => Seq(line).filter(_.nonEmpty)
        case Some(m) =>
          val block = m.group(1).toIntOption.flatMap(pres.lift).toSeq.flatMap(code => Seq("```", code, "```"))
          Seq(line.substring(0, m.start).trim).filter(_.nonEmpty) ++ block ++ expand(line.substring(m.end).trim)
      }
    normalised
      .split("\n", -1)
      .flatMap(line => if (PreToken.findFirstIn(line).isDefined) expand(line) else Seq(line))
      .mkString("\n")
      .trim
  }

  /** A `<pre>` block's place while the text is formatted; [[extractContent]] puts its text back (#3013). */
  private def preToken(index: Int): String = s"\uE000pre$index\uE000"
  private val PreToken                     = "\uE000pre(\\d+)\uE000".r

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

  private val BlockTags = Set(
    "p",
    "div",
    "section",
    "article",
    "main",
    "header",
    "form",
    "fieldset",
    "figure",
    "figcaption",
    "details",
    "summary",
    "dl",
    "dt",
    "dd",
    "address",
    "center"
  )

  /**
   * An element's text with its structure (#3013): a heading, paragraph, list item and table row on lines of their
   * own, blocks separated by a blank line, `<pre>` kept whole, and every container formatted recursively, not only
   * the main element's direct children.
   */
  private def formatElement(element: Element, pres: scala.collection.mutable.ArrayBuffer[String]): String = {
    if (element == null) return ""
    val sb = new StringBuilder
    format(element, sb, pres)
    sb.toString
  }

  private def format(element: Element, sb: StringBuilder, pres: scala.collection.mutable.ArrayBuffer[String]): Unit =
    element.childNodes().asScala.foreach {
      case textNode: TextNode =>
        // whitespace between inline elements is a word break (`<b>Hello</b> <i>world</i>`): kept as one space, which
        // the line normalisation trims away where it ends up beside a block boundary
        val text = textNode.text()
        if (text.trim.nonEmpty) sb.append(text) else if (text.nonEmpty) sb.append(' ')

      case child: Element =>
        child.tagName().toLowerCase(java.util.Locale.ROOT) match {
          case "h1" | "h2" | "h3" | "h4" | "h5" | "h6" =>
            sb.append("\n\n").append(child.text().trim).append("\n\n")

          case "ul" | "ol" =>
            sb.append("\n")
            child.children().asScala.filter(_.tagName == "li").foreach { li =>
              val item = new StringBuilder
              format(li, item, pres)
              sb.append("• ").append(item.toString.trim.replaceAll("\n+", " ")).append("\n")
            }
            sb.append("\n")

          case "br" =>
            sb.append("\n")

          case "pre" =>
            pres += child.wholeText().stripTrailing()
            sb.append("\n").append(preToken(pres.size - 1)).append("\n")

          case "blockquote" =>
            val quoted = new StringBuilder
            format(child, quoted, pres)
            sb.append("\n\n")
            quoted.toString.trim.split("\n").foreach(line => sb.append("> ").append(line).append("\n"))
            sb.append("\n")

          case "table" =>
            sb.append("\n\n")
            child.select("tr").asScala.foreach { tr =>
              sb.append(tr.select("td, th").asScala.map(_.text().trim).mkString(" | ")).append("\n")
            }
            sb.append("\n")

          case tag if BlockTags.contains(tag) =>
            sb.append("\n\n")
            format(child, sb, pres)
            sb.append("\n\n")

          case _ =>
            // inline: its text in the flow of the line
            format(child, sb, pres)
        }

      case _ => // Ignore other node types
    }
}
