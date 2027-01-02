package org.llm4s.extract

import org.apache.pdfbox.contentstream.operator.Operator
import org.apache.pdfbox.cos.{ COSBase, COSDictionary, COSName }
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.graphics.form.{ PDFormXObject, PDTransparencyGroup }
import org.apache.pdfbox.text.{ PDFTextStripper, TextPosition }
import org.apache.poi.xwpf.usermodel.XWPFDocument
import org.apache.tika.Tika
import org.apache.tika.config.TikaConfig
import org.apache.tika.mime.MediaType
import org.apache.tika.parser.{ CompositeParser, ParseContext, Parser }
import org.llm4s.error.ProcessingError
import org.llm4s.types.Result

import java.io.{ ByteArrayInputStream, File }
import scala.util.{ Failure, Success, Try, Using }

/**
 * The [[DocumentExtractor]] implementation, backed by Apache Tika, PDFBox and POI.
 *
 * Reads, with no further dependency:
 *   - PDF documents via Apache PDFBox
 *   - Word documents (.docx) via Apache POI
 *   - Text files, in the charset their byte-order mark or Content-Type names, else UTF-8
 *   - HTML (as its text), XML and JSON
 *
 * `llm4s-rag-documents` depends on `tika-core` alone, which detects formats but parses none (#3013). Any other format, such as
 * `.doc`, `.rtf`, `.pptx`, `.xlsx`, `.odt` or `.epub`, is read only when the application adds the Apache Tika parser
 * module for it to its own build (`org.apache.tika:tika-parser-microsoft-module` for the Microsoft formats,
 * `tika-parser-miscoffice-module` for OpenDocument and EPUB, or `tika-parsers-standard-package` for all of them, at
 * the `tika-core` version `llm4s-rag-documents` uses): Tika finds a parser module on the classpath. Without one, such a format
 * is a `ProcessingError` whose `operation` is `unsupported-format` and whose message names the format and the module
 * to add. Text over 50 million characters is an error (`extracted-text-too-long`), never silently truncated, and so is
 * a PDF page that draws more than [[MaxPdfGlyphsPerPage]] characters (`pdf-page-too-dense`), or a PDF that unpacks to
 * far more than its size explains (`pdf-unpacks-too-large`).
 *
 * This object is the single Tika/PDFBox/POI entry point in the library. It replaces both
 * `org.llm4s.extract.TikaDocumentExtractor` and
 * `org.llm4s.llmconnect.extractors.UniversalExtractor`, which were independent
 * implementations of the same job.
 */
object TikaDocumentExtractor extends BytesDocumentExtractor {

  /** The most characters a Tika parser's extraction returns; a longer text is an error, not cut short (#3013). */
  val MaxExtractedChars: Int = 50 * 1000 * 1000

  // one character over the limit, so a text cut at it is told from one that fits (#3013)
  private val tika = { val t = new Tika(); t.setMaxStringLength(MaxExtractedChars + 1); t }

  // the parsers Tika found on the classpath, by media type: none when only tika-core is there
  private lazy val tikaParsers: java.util.Map[MediaType, Parser] = tika.getParser match {
    case composite: CompositeParser => composite.getParsers(new ParseContext())
    case _                          => java.util.Collections.emptyMap()
  }
  private lazy val mediaTypes = TikaConfig.getDefaultConfig.getMediaTypeRegistry

  /**
   * Whether a Tika parser on the classpath reads `mimeType` itself, as one does once the application adds the Tika
   * parser module for it to its build. `tika-core` alone has none. A parser of a type it is a kind of does not count:
   * Tika's text parser would read an RTF file (a kind of `text/plain`) as its markup.
   */
  def hasTikaParser(mimeType: String): Boolean =
    Option(MediaType.parse(mimeType)).exists(parsed =>
      tikaParsers.containsKey(mediaTypes.normalize(parsed.getBaseType))
    )

  /**
   * The most characters one PDF page may draw (#4422). PDFBox holds an object for every character a page draws until
   * the page is written, so a page that draws one string again and again costs gigabytes of memory from a file of a
   * few kilobytes. A page that draws more is a `pdf-page-too-dense` error, never cut short. So is one whose text is
   * over 20 times as long as this, which `/ActualText` can make it. A dense printed page draws well under 20,000; a
   * long export on one page, such as a sheet of several thousand rows, can draw a few hundred thousand, which this
   * reads in a heap of about 512 MB.
   */
  val MaxPdfGlyphsPerPage: Int = 300 * 1000

  /** The largest file `extractFromPath` reads: 256 MiB. A larger one is refused before it is read (#3012). */
  val MaxFileBytes: Long = DocumentExtractor.MaxFileBytes

  // MIME type constants -- the single source of truth for format dispatch.
  private val PdfMime  = "application/pdf"
  private val DocxMime = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"

  override def detectMimeType(content: Array[Byte], filename: String): String =
    tika.detect(content, filename)

  /** Detect the MIME type of a file on disk, from its content and name. */
  override def detectMimeType(file: File): String =
    Try(tika.detect(file)).getOrElse("application/octet-stream")

  /**
   * PDF, DOCX, text, HTML, XML and JSON, and any document format a Tika parser module on the classpath reads (#3013).
   * Images, audio and video are not documents here, whatever parser is present: they are media (`MediaExtractor`).
   */
  override def canExtract(mimeType: String): Boolean = {
    val mime = DocumentFormat.baseMimeType(mimeType)
    mime == PdfMime ||
    mime == DocxMime ||
    TextDocumentExtractor.canExtract(mime) ||
    (!isMedia(mime) && hasTikaParser(mime))
  }

  override protected def extractText(content: Array[Byte], mimeType: String, filename: String): Result[String] =
    // a derived text's trailing whitespace is the extractor's (PDFBox and POI end with a line break), not the document's
    DocumentFormat.baseMimeType(mimeType) match {
      case PdfMime  => extractPDF(content, filename).map(_.stripTrailing)
      case DocxMime => extractDocx(content, filename).map(_.stripTrailing)
      case _ =>
        TextDocumentExtractor
          .textOf(content, mimeType, filename)
          // a parser module the application added, if it has one for this format
          .getOrElse(extractWithTika(content, filename, mimeType).map(_.stripTrailing))
    }

  private def extractPDF(content: Array[Byte], filename: String): Result[String] =
    extractPDF(content, filename, MaxExtractedChars, MaxPdfGlyphsPerPage)

  private[extract] def extractPDF(
    content: Array[Byte],
    filename: String,
    maxChars: Int,
    maxGlyphsPerPage: Int
  ): Result[String] =
    extractPDF(content, filename, maxChars, maxGlyphsPerPage, PdfLimits.forFile(content.length))

  /**
   * A PDF's text, at most `maxChars` characters of it, from pages that draw at most `maxGlyphsPerPage` characters
   * each (#4422). The text is written into a bounded buffer as each page is read, and a page stops being read at the
   * first character past either limit, its `/ActualText` replacements counted, so the text a PDF yields cannot take
   * more memory than its limits allow. Nor can what PDFBox unpacks and parses to read it, which is held to `limits`.
   */
  private[extract] def extractPDF(
    content: Array[Byte],
    filename: String,
    maxChars: Int,
    maxGlyphsPerPage: Int,
    limits: PdfLimits
  ): Result[String] =
    Try {
      val meters = new PdfMeters(limits)
      Using.resource(new BoundedPdfParser(content, meters).parse()) { doc =>
        val text = new BoundedText(maxChars)
        new BoundedTextStripper(maxGlyphsPerPage, maxChars, meters).writeText(doc, text)
        text.toString
      }
    } match {
      case Failure(_: BoundedText.Full) => Left(tooLong(filename, maxChars))
      case Failure(tooMuch: PdfMeter.TooMuch) =>
        Left(
          ProcessingError(
            "pdf-unpacks-too-large",
            s"'$filename' takes ${tooMuch.reason}: not extracted, as a PDF of its size (${content.length} bytes) " +
              "should take far less",
            None
          )
        )
      case Failure(dense: BoundedTextStripper.PageTooDense) =>
        Left(
          ProcessingError(
            "pdf-page-too-dense",
            s"'$filename' page ${dense.page} ${dense.text}: not extracted, as reading it would hold an object for " +
              "each of them in memory",
            None
          )
        )
      case Success(text) if text.trim.isEmpty =>
        // an image-only (scanned) PDF has no text layer: a failure, not an empty document a sync would delete (#3013)
        Left(ProcessingError("pdf-extraction", s"'$filename' has no text layer (a scanned PDF needs OCR)", None))
      case Success(text) =>
        logger.debug(s"PDF extraction successful for $filename: ${text.length} characters")
        Right(text)
      case Failure(ex) =>
        logger.error(s"PDF extraction failed for $filename: ${ex.getMessage}", ex)
        Left(
          ProcessingError("pdf-extraction", s"Failed to extract text from PDF '$filename': ${ex.getMessage}", Some(ex))
        )
    }

  private def extractDocx(content: Array[Byte], filename: String): Result[String] =
    Try {
      Using.resource(new ByteArrayInputStream(content)) { bis =>
        // every part's text, tables, headers, footers, footnotes and text boxes too, not the body paragraphs alone
        Using.resource(new XWPFDocument(bis)) { doc =>
          Using.resource(new org.apache.poi.xwpf.extractor.XWPFWordExtractor(doc))(_.getText)
        }
      }
    } match {
      case Success(text) =>
        logger.debug(s"DOCX extraction successful for $filename: ${text.length} characters")
        Right(text)
      case Failure(ex) =>
        logger.error(s"DOCX extraction failed for $filename: ${ex.getMessage}", ex)
        Left(
          ProcessingError(
            "docx-extraction",
            s"Failed to extract text from DOCX '$filename': ${ex.getMessage}",
            Some(ex)
          )
        )
    }

  private def isMedia(mime: String): Boolean =
    mime.startsWith("image/") || mime.startsWith("audio/") || mime.startsWith("video/")

  private def extractWithTika(content: Array[Byte], filename: String, mimeType: String): Result[String] =
    if (!hasTikaParser(mimeType)) Left(unsupportedFormat(filename, mimeType))
    else
      Try {
        Using.resource(new ByteArrayInputStream(content))(bis => tika.parseToString(bis))
      } match {
        case Success(text) if text.trim.nonEmpty =>
          logger.debug(s"Tika extraction successful for $filename: ${text.length} characters")
          withinLimit(text, filename, MaxExtractedChars)
        case Success(_) =>
          logger.warn(s"No text extracted from $filename")
          Left(ProcessingError("tika-extraction", s"No text extracted from '$filename' ($mimeType)", None))
        case Failure(ex) =>
          logger.error(s"Tika extraction failed for $filename: ${ex.getMessage}", ex)
          Left(
            ProcessingError("tika-extraction", s"Failed to extract text from '$filename': ${ex.getMessage}", Some(ex))
          )
      }

  /**
   * `text`, or an error when it is over `limit` characters: Tika stops one character past the limit, so a document
   * cut short is reported rather than indexed as if whole (#3013).
   */
  private[extract] def withinLimit(text: String, filename: String, limit: Int): Result[String] =
    if (text.length <= limit) Right(text) else Left(tooLong(filename, limit))

  private def tooLong(filename: String, limit: Int): ProcessingError =
    ProcessingError(
      "extracted-text-too-long",
      s"'$filename' has over $limit characters of text: not extracted, as it would be cut short",
      None
    )

  /**
   * The error for a format no extractor here reads and no Tika parser on the classpath reads either (#3013): it
   * names the format and the parser module that adds it.
   */
  private def unsupportedFormat(filename: String, mimeType: String): ProcessingError = {
    val ext = filename.lastIndexOf('.') match {
      case -1 => ""
      case i  => s" (.${filename.substring(i + 1).toLowerCase(java.util.Locale.ROOT)})"
    }
    ProcessingError(
      "unsupported-format",
      s"'$filename' is $mimeType$ext, which llm4s-rag does not read: it reads PDF, DOCX, HTML, XML, JSON and text. " +
        s"To read this format add an Apache Tika parser module for it to your build, at tika-core's version " +
        s"(${tikaVersion}): org.apache.tika:tika-parser-microsoft-module for .doc, .rtf, .ppt(x) and .xls(x), " +
        "tika-parser-miscoffice-module for .odt and .epub, or tika-parsers-standard-package for all of them",
      None
    )
  }

  private lazy val tikaVersion: String = Option(classOf[Tika].getPackage.getImplementationVersion).getOrElse("3.x")
}

/**
 * A `Writer` that keeps at most `limit` characters, and fails the write that would pass it (#4422), so a PDF's text is
 * never held beyond the extraction limit, nor cut short.
 */
final private[extract] class BoundedText(limit: Int) extends java.io.Writer {
  private val text = new java.lang.StringBuilder

  override def write(chars: Array[Char], offset: Int, length: Int): Unit = {
    room(length)
    text.append(chars, offset, length)
  }

  override def write(string: String, offset: Int, length: Int): Unit = {
    room(length)
    text.append(string, offset, offset + length)
  }

  private def room(length: Int): Unit =
    if (length > limit - text.length) throw new BoundedText.Full

  override def flush(): Unit    = ()
  override def close(): Unit    = ()
  override def toString: String = text.toString
}

private[extract] object BoundedText {

  /** The text passed its limit. No stack trace and no suppressed exceptions: it is control flow, caught by the caller. */
  final class Full extends RuntimeException("extracted text over its limit", null, false, false)
}

/**
 * A `PDFTextStripper` that stops a page at the first character past `maxGlyphsPerPage`, or once the text it keeps for
 * the page passes `maxChars` (#4422). The stripper keeps a `TextPosition` for every character of a page until the page
 * is written, about a kilobyte each, so the glyph count is checked before a character is kept. One glyph can carry any
 * amount of text: inside marked content with an `/ActualText`, the stripper gives the glyph that whole string, decoded
 * afresh each time. So the text is counted too, after the stripper has swapped it in.
 *
 * What a page makes PDFBox hold besides its text is counted in `meters`, and its content is unpacked as it is read.
 */
final private[extract] class BoundedTextStripper(maxGlyphsPerPage: Int, maxChars: Int, meters: PdfMeters)
    extends PDFTextStripper {
  private var glyphs = 0
  private var chars  = 0L
  // what the content being read holds between two operators: the graphics states saved, and, in a form, what the
  // content that draws the form holds
  private var held = PdfSize.Zero

  override def processPage(page: PDPage): Unit = {
    glyphs = 0
    chars = 0L
    held = PdfSize.Zero
    meters.forPage(getCurrentPageNo) {
      super.processPage(PdfContent.ofPage(page, meters))
      meters.refusal.foreach(throw _)
    }
  }

  override protected def processOperator(operator: Operator, operands: java.util.List[COSBase]): Unit = {
    super.processOperator(operator, operands)
    meters.content.to(held)
  }

  override def showForm(form: PDFormXObject): Unit = within(super.showForm(PdfContent.ofForm(form, meters)))

  override def showTransparencyGroup(group: PDTransparencyGroup): Unit =
    within(super.showTransparencyGroup(PdfContent.ofGroup(group, meters)))

  /** Draws a form: until it is done, what has been read of the content that draws it stays held. */
  private def within(drawForm: => Unit): Unit = {
    val outside = held
    held = meters.content.held
    val drawn = Try(drawForm)
    held = outside
    drawn.get
  }

  override def saveGraphicsState(): Unit = {
    super.saveGraphicsState()
    held = held.copy(tokens = held.tokens + BoundedTextStripper.GraphicsStateTokens)
  }

  override def restoreGraphicsState(): Unit = {
    super.restoreGraphicsState()
    held = held.copy(tokens = held.tokens - BoundedTextStripper.GraphicsStateTokens)
  }

  override def beginMarkedContentSequence(tag: COSName, properties: COSDictionary): Unit = {
    meters.marked.addToken()
    super.beginMarkedContentSequence(tag, properties)
  }

  override def endMarkedContentSequence(): Unit = {
    val open = meters.marked.held
    meters.marked.to(open.copy(tokens = math.max(0, open.tokens - 1)))
    super.endMarkedContentSequence()
  }

  override protected def processTextPosition(text: TextPosition): Unit = {
    glyphs += 1
    if (glyphs > maxGlyphsPerPage) tooDense(s"draws over $maxGlyphsPerPage characters")
    meters.whole.addBytes(BoundedTextStripper.GlyphBytes)
    super.processTextPosition(text)
    chars += Option(text.getUnicode).fold(0)(_.length)
    if (chars > maxChars) throw new BoundedText.Full
    val maxCharsPerPage = maxGlyphsPerPage.toLong * BoundedTextStripper.CharsPerGlyph
    if (chars > maxCharsPerPage) tooDense(s"has over $maxCharsPerPage characters of text")
  }

  private def tooDense(text: String): Nothing = throw new BoundedTextStripper.PageTooDense(getCurrentPageNo, text)
}

private[extract] object BoundedTextStripper {

  /** What a saved graphics state counts for: it takes about the memory of this many tokens. */
  private val GraphicsStateTokens = 5

  /** What a glyph counts for in all that a PDF unpacks: it takes about the time of reading this many bytes. */
  private val GlyphBytes = 16

  /**
   * A page's text may be this many times its glyph limit: 6 million characters, which take about the heap that the
   * glyphs do. A glyph is a character, or a few, but one that carries an `/ActualText` stands for all of it, and the
   * 50 million of a whole document would take a gigabyte more on one page.
   */
  private val CharsPerGlyph = 20

  /** `page` (from 1) draws more characters than the limit. Control flow, as [[BoundedText.Full]]. */
  final class PageTooDense(val page: Int, val text: String)
      extends RuntimeException(s"page $page $text", null, false, false)
}

/** Registers [[TikaDocumentExtractor]] as [[DocumentExtractor.default]] (`META-INF/services`). */
final private[llm4s] class TikaDocumentExtractorProvider extends DocumentExtractorProvider {
  override def extractor: DocumentExtractor = TikaDocumentExtractor
}
