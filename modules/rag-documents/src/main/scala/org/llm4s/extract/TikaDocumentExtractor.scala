package org.llm4s.extract

import org.apache.pdfbox.Loader
import org.apache.pdfbox.text.PDFTextStripper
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
 * to add. Text over 50 million characters is an error (`extracted-text-too-long`), never silently truncated.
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
    Try {
      Using.resource(Loader.loadPDF(content)) { doc =>
        val stripper = new PDFTextStripper()
        stripper.getText(doc)
      }
    } match {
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
    if (text.length <= limit) Right(text)
    else
      Left(
        ProcessingError(
          "extracted-text-too-long",
          s"'$filename' has over $limit characters of text: not extracted, as it would be cut short",
          None
        )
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

/** Registers [[TikaDocumentExtractor]] as [[DocumentExtractor.default]] (`META-INF/services`). */
final private[llm4s] class TikaDocumentExtractorProvider extends DocumentExtractorProvider {
  override def extractor: DocumentExtractor = TikaDocumentExtractor
}
