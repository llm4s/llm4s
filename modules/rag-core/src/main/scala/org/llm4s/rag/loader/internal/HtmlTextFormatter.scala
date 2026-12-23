package org.llm4s.rag.loader.internal

import org.jsoup.nodes.{ Element, Node, TextNode }
import org.llm4s.chunking.CodeFence

import scala.annotation.tailrec
import scala.collection.mutable.ArrayBuffer
import scala.jdk.CollectionConverters._

/**
 * An element's text with its structure (#3013, #4226), for [[HtmlContentExtractor]]:
 *
 *  - a heading, paragraph or other block stands on lines of its own, separated by a blank line;
 *  - a list item is a line, after `•` or, in an `<ol>`, the label a browser shows (`start`, `value`, `reversed` and
 *    `type` are read), and a nested list's items are lines of their own, indented two spaces a level;
 *  - a table row is a line, its cells separated by ` | `, after the table's caption. A row that lays out a page rather
 *    than data (a cell holding several lines of code, a heading above its text, or another table; or the row's only
 *    cell holding several lines) is written as its cells' own blocks, one after the other;
 *  - a `<pre>` is fenced and kept as it was, one line for each line a browser shows.
 *
 * Every part of the element's text is written once. One instance formats one element.
 */
final private[internal] class HtmlTextFormatter {
  import HtmlTextFormatter._

  /** The text of each `<pre>`, by the index in its token. */
  private val pres = ArrayBuffer.empty[String]

  /** How many `<blockquote>`s the node being written is in. */
  private var quoteDepth = 0

  def format(root: Element): String = {
    // The page's own markers, removed from the decoded text (Jsoup has already turned `&#xE000;` into one), so the only
    // ones left are those written below
    root.getAllElements.asScala.foreach(_.textNodes().asScala.foreach { node =>
      val whole = node.getWholeText
      if (whole.exists(isMarker)) node.text(whole.filterNot(isMarker))
    })
    layout(contentOf(root))
  }

  /**
   * The final text. Only spaces and tabs are collapsed, within a line: the newlines written below are the structure the
   * chunkers split on (#3013). Each `<pre>` is a token while the text is formatted and normalised, so a list's or a
   * quote's rewriting never reaches it, and its text is put back, as it was, only at the end: a token inside a line
   * (`• <token>`, `> <token>`) becomes that line's text, then the fenced block on lines of its own.
   */
  private def layout(text: String): String =
    text
      .split("\n", -1)
      .map(tidy)
      .mkString("\n")
      .replaceAll("\n{3,}", "\n\n")
      .trim
      .split("\n", -1)
      .flatMap(line => if (PreToken.findFirstIn(line).isDefined) expand(line) else Seq(render(line)))
      .mkString("\n")
      .trim

  /**
   * The text before a token on its line, the block, then the rest of the line, itself expanded. A token is never
   * output, and only an index this formatter issued is replaced; anything else matching the pattern is dropped.
   */
  private def expand(line: String): Seq[String] =
    PreToken.findFirstMatchIn(line) match {
      case None => Seq(render(line)).filter(_.trim.nonEmpty)
      case Some(m) =>
        val block = preText(m.group(1)).toSeq.flatMap { code =>
          val fence = CodeFence.around(code)
          Seq(fence, code, fence)
        }
        Seq(render(line.substring(0, m.start)).stripTrailing()).filter(_.nonEmpty) ++ block ++
          expand(line.substring(m.end).trim)
    }

  private def preText(index: String): Option[String] = index.toIntOption.flatMap(pres.lift)

  private def contentOf(element: Element): String = {
    val sb = new StringBuilder
    element.childNodes().asScala.foreach(write(_, sb))
    sb.toString
  }

  private def write(node: Node, sb: StringBuilder): Unit = node match {
    case textNode: TextNode =>
      // whitespace between inline elements is a word break (`<b>Hello</b> <i>world</i>`): kept as one space, which
      // the line normalisation trims away where it ends up beside a block boundary
      val text = textNode.text()
      if (text.trim.nonEmpty) sb.append(text) else if (text.nonEmpty) sb.append(' ')

    case child: Element =>
      tagOf(child) match {
        case "h1" | "h2" | "h3" | "h4" | "h5" | "h6" =>
          sb.append("\n\n").append(child.text().trim).append("\n\n")

        case tag if ListTags.contains(tag) => writeLines(listLines(child), sb)

        // an item outside any list, which a browser shows as one
        case "li" =>
          if (!sb.lastOption.contains('\n')) sb.append("\n")
          itemLines(child, Bullet).foreach(line => sb.append(line).append("\n"))

        case "br" => sb.append("\n")

        case "hr" => sb.append("\n\n")

        case "pre" =>
          pres += codeOf(child)
          sb.append("\n").append(preToken(pres.size - 1)).append("\n")

        case "blockquote" if quoteDepth < MaxQuoteDepth =>
          sb.append("\n\n")
          quoteDepth += 1
          val quoted = contentOf(child)
          quoteDepth -= 1
          quoted.trim.split("\n").foreach { line =>
            sb.append(OwnLine).append(s"> ${withoutOwnLine(tidy(line))}".trim).append("\n")
          }
          sb.append("\n")

        case "table" =>
          sb.append("\n\n")
          writeTable(child, sb)
          sb.append("\n")

        // a quote nested deeper than `MaxQuoteDepth` is a block of the quote it is in
        case tag if tag == "blockquote" || BlockTags.contains(tag) =>
          sb.append("\n\n")
          child.childNodes().asScala.foreach(write(_, sb))
          sb.append("\n\n")

        // inline: its text in the flow of the line
        case _ => child.childNodes().asScala.foreach(write(_, sb))
      }

    case _ => // Ignore other node types
  }

  private def writeLines(lines: Seq[String], sb: StringBuilder): Unit = {
    sb.append("\n")
    lines.foreach(line => sb.append(line).append("\n"))
    sb.append("\n")
  }

  /** The non-blank lines of an element's formatted text. */
  private def linesOf(formatted: String): Seq[String] =
    formatted.split("\n").toSeq.map(tidy).filter(_.nonEmpty)

  /**
   * A list's lines. Its items are normally its children, but pages also put a nested list, a wrapper element or text
   * straight inside a list, and a browser shows all of them.
   */
  private def listLines(list: Element): Seq[String] = {
    val ordered = tagOf(list) == "ol"
    val step    = if (ordered && list.hasAttr("reversed")) -1L else 1L
    val lines   = Seq.newBuilder[String]
    var number: Long =
      intAttr(list, "start").getOrElse(if (step < 0) list.children().asScala.count(tagOf(_) == "li").toLong else 1L)

    def walk(container: Element): Unit = container.childNodes().asScala.foreach {
      case text: TextNode => lines ++= linesOf(text.text()).map(line => s"$OwnLine$line")
      case li: Element if tagOf(li) == "li" =>
        if (ordered) number = intAttr(li, "value").getOrElse(number)
        lines ++= itemLines(li, if (ordered) s"${label(number, list.attr("type"))}." else Bullet)
        number += step
      case nested: Element if ListTags.contains(tagOf(nested)) => lines ++= listLines(nested).map(indented)
      case wrapper: Element if wrapsItems(wrapper)             => walk(wrapper)
      case other: Element =>
        val sb = new StringBuilder
        write(other, sb)
        lines ++= linesOf(sb.toString).map(line => s"$OwnLine${withoutOwnLine(line)}")
      case _ => ()
    }
    walk(list)
    lines.result()
  }

  /**
   * An item's lines: its text on one line after the marker, then the parts that have lines of their own (a nested
   * list, a table, a quote) and any text after those, indented below it. An item with no text at all has no line.
   */
  private def itemLines(li: Element, marker: String): Seq[String] = {
    val lines = linesOf(contentOf(li))
    if (lines.isEmpty) Seq.empty
    else {
      val (lead, rest) = lines.span(line => !isOwnLine(line))
      val first        = s"$OwnLine$marker ${lead.mkString(" ")}".trim
      first +: joinProse(rest).map(indented)
    }
  }

  /** Consecutive lines of plain text joined into one, with the lines that must stand alone left as they are. */
  private def joinProse(lines: Seq[String]): Seq[String] = {
    val joined = Seq.newBuilder[String]
    @tailrec def loop(rest: List[String]): Unit = rest match {
      case Nil                             => ()
      case line :: more if isOwnLine(line) => joined += line; loop(more)
      case _ =>
        val (prose, more) = rest.span(line => !isOwnLine(line))
        joined += prose.mkString(" ")
        loop(more)
    }
    loop(lines.toList)
    joined.result()
  }

  private def writeTable(table: Element, sb: StringBuilder): Unit = {
    val children = table.children().asScala.toSeq
    children.filter(tagOf(_) == "caption").foreach { caption =>
      val text = onOneLine(contentOf(caption))
      if (text.nonEmpty) sb.append(OwnLine).append(text).append("\n")
    }
    // the table's own rows and cells: `select` would also find those of a table nested in a cell, and write them again
    children
      .flatMap(child => if (RowGroups.contains(tagOf(child))) child.children().asScala.toSeq else Seq(child))
      .filter(tagOf(_) == "tr")
      .map(_.children().asScala.toSeq.filter(cell => CellTags.contains(tagOf(cell))))
      .foreach { row =>
        val cells = row.map(cell => cell -> contentOf(cell))
        if (laysOutPage(cells)) cells.foreach((_, text) => sb.append("\n\n").append(text).append("\n\n"))
        else {
          val texts = cells.map((_, text) => onOneLine(text))
          if (texts.exists(_.nonEmpty)) sb.append(OwnLine).append(tidy(texts.mkString(" | "))).append("\n")
        }
      }
  }

  /** Whether a row's cells hold content that one line cannot: see the class's description. */
  private def laysOutPage(cells: Seq[(Element, String)]): Boolean =
    cells.exists { (cell, text) =>
      val several = linesOf(text).size > 1
      !cell.select("table").isEmpty ||
      PreToken.findAllMatchIn(text).flatMap(m => preText(m.group(1))).exists(_.strip().contains('\n')) ||
      (several && (cells.size == 1 || !cell.select("h1, h2, h3, h4, h5, h6, blockquote").isEmpty))
    }

  /** Formatted text as part of one line: a `<pre>` in it (a command in a table cell) is its text, unfenced. */
  private def onOneLine(formatted: String): String = {
    val line = linesOf(formatted).map(_.filterNot(c => c == OwnLine || c == Indent)).mkString(" ")
    PreToken.replaceAllIn(
      line,
      m => scala.util.matching.Regex.quoteReplacement(preText(m.group(1)).fold("")(_.strip()))
    )
  }
}

private[internal] object HtmlTextFormatter {

  // Private-use characters, which String.trim leaves alone, marking the text while it is formatted. None is output.
  /** Around the index of a `<pre>` block, in its place while the text is formatted (#3013). */
  private val PreMark = '\uE000'

  /** Starts a line that is never joined with its neighbours: an item, a table row, a quote's line. */
  private val OwnLine = '\uE001'

  /** One level of indentation, which would be trimmed away if it were written as spaces. */
  private val Indent = '\uE002'

  private def isMarker(c: Char): Boolean = c >= PreMark && c <= Indent

  private def preToken(index: Int): String = s"${PreMark}pre$index$PreMark"
  private val PreToken                     = "\uE000pre(\\d+)\uE000".r

  private val Bullet = "•"

  private val ListTags  = Set("ul", "ol", "menu", "dir")
  private val RowGroups = Set("thead", "tbody", "tfoot")
  private val CellTags  = Set("td", "th")

  private val BlockTags = Set(
    "p",
    "div",
    "section",
    "article",
    "main",
    "header",
    "form",
    "fieldset",
    "legend",
    "figure",
    "figcaption",
    "details",
    "summary",
    "dialog",
    "hgroup",
    "dl",
    "dt",
    "dd",
    "address",
    "center"
  )

  private def tagOf(element: Element): String = element.tagName().toLowerCase(java.util.Locale.ROOT)

  /** A line with its spaces collapsed; one written on its own is tidy already, however many lists it is nested in. */
  private def tidy(line: String): String =
    if (isOwnLine(line)) line else line.replaceAll("[ \t\u00a0]+", " ").trim

  private def isOwnLine(line: String): Boolean = line.headOption.contains(OwnLine)

  private def withoutOwnLine(line: String): String = line.stripPrefix(OwnLine.toString)

  /** The deepest indentation written: a list nested further is indented no more, so a line's length stays bounded. */
  private[internal] val MaxIndent = 16

  /**
   * The most `> ` a line is given. Every level of quoting rewrites each of its lines, so without a bound a page of
   * nested quotes is written out many times over (#4239).
   */
  private[internal] val MaxQuoteDepth = 16

  /** `line` one level deeper, on a line of its own. */
  private def indented(line: String): String = {
    val text = withoutOwnLine(line)
    if (text.startsWith(Indent.toString * MaxIndent)) s"$OwnLine$text" else s"$OwnLine$Indent$text"
  }

  /** A finished line: its markers gone, its indentation written as spaces. */
  private def render(line: String): String =
    if (line.exists(isMarker)) line.replace(OwnLine.toString, "").replace(Indent.toString, "  ") else line

  /** Whether an element that is not a list holds a list's items: `<ul><div><li>`. */
  private def wrapsItems(element: Element): Boolean =
    !BlockedWrappers.contains(tagOf(element)) &&
      element.children().asScala.exists(child => tagOf(child) == "li" || wrapsItems(child))

  /** Elements whose items, if any, are their own: written as themselves, never unwrapped. */
  private val BlockedWrappers = ListTags ++ Set("li", "table", "blockquote", "pre")

  private def intAttr(element: Element, name: String): Option[Long] =
    element.attr(name).trim.toIntOption.map(_.toLong)

  /** The label a browser shows for an `<ol>`'s item: decimal, or the letters or roman numerals its `type` asks for. */
  private[internal] def label(number: Long, listType: String): String = listType.trim match {
    case "a" if number > 0                    => letters(number)
    case "A" if number > 0                    => letters(number).toUpperCase(java.util.Locale.ROOT)
    case "i" if number > 0 && number <= 3999L => roman(number.toInt)
    case "I" if number > 0 && number <= 3999L => roman(number.toInt).toUpperCase(java.util.Locale.ROOT)
    case _                                    => number.toString
  }

  /** 1 is `a`, 26 is `z`, 27 is `aa`. */
  private def letters(number: Long): String =
    Iterator
      .iterate(number)(n => (n - 1) / 26)
      .takeWhile(_ > 0)
      .map(n => ('a' + ((n - 1) % 26).toInt).toChar)
      .mkString
      .reverse

  private val RomanDigits = Seq(
    1000 -> "m",
    900  -> "cm",
    500  -> "d",
    400  -> "cd",
    100  -> "c",
    90   -> "xc",
    50   -> "l",
    40   -> "xl",
    10   -> "x",
    9    -> "ix",
    5    -> "v",
    4    -> "iv",
    1    -> "i"
  )

  private def roman(number: Int): String =
    RomanDigits
      .foldLeft(("", number)) { case ((text, left), (value, digits)) =>
        (text + digits * (left / value), left % value)
      }
      ._1

  /**
   * A `<pre>`'s text, whitespace and all. Highlighters mark up each line of code as an element of its own, often with no
   * newline between them (`<pre><code><div>a</div><div>b</div>`), so a block element starts and ends a line here too.
   */
  private def codeOf(pre: Element): String = {
    val sb                = new StringBuilder
    def startLine(): Unit = if (sb.nonEmpty && sb.last != '\n') sb.append('\n')
    def walk(n: Node): Unit = n match {
      case text: TextNode                 => sb.append(text.getWholeText)
      case e: Element if tagOf(e) == "br" => sb.append('\n')
      case e: Element if CodeLineTags.contains(tagOf(e)) =>
        startLine()
        e.childNodes().asScala.foreach(walk)
        startLine()
      case e: Element => e.childNodes().asScala.foreach(walk)
      case _          => ()
    }
    pre.childNodes().asScala.foreach(walk)
    sb.toString.stripTrailing()
  }

  private val CodeLineTags = BlockTags ++ ListTags ++ Set("li", "tr", "table", "blockquote", "pre")
}
