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
import org.slf4j.LoggerFactory

import java.io.{ ByteArrayInputStream, File, InputStream }
import java.nio.file.Files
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
 * `llm4s-rag` depends on `tika-core` alone, which detects formats but parses none (#3013). Any other format, such as
 * `.doc`, `.rtf`, `.pptx`, `.xlsx`, `.odt` or `.epub`, is read only when the application adds the Apache Tika parser
 * module for it to its own build (`org.apache.tika:tika-parser-microsoft-module` for the Microsoft formats,
 * `tika-parser-miscoffice-module` for OpenDocument and EPUB, or `tika-parsers-standard-package` for all of them, at
 * the `tika-core` version `llm4s-rag` uses): Tika finds a parser module on the classpath. Without one, such a format
 * is a `ProcessingError` whose `operation` is `unsupported-format` and whose message names the format and the module
 * to add. Text over 50 million characters is an error (`extracted-text-too-long`), never silently truncated.
 *
 * This object is the single Tika/PDFBox/POI entry point in the library. It replaces both
 * `org.llm4s.extract.TikaDocumentExtractor` and
 * `org.llm4s.llmconnect.extractors.UniversalExtractor`, which were independent
 * implementations of the same job.
 */
object TikaDocumentExtractor extends DocumentExtractor {

  private val logger = LoggerFactory.getLogger(getClass)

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
  val MaxFileBytes: Long = 256L * 1024 * 1024

  // MIME type constants -- the single source of truth for format dispatch.
  private val PdfMime  = "application/pdf"
  private val DocxMime = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"

  override def extract(
    content: Array[Byte],
    filename: String,
    mimeType: Option[String] = None
  ): Result[ExtractedDocument] = {
    val detectedMime = mimeType.getOrElse(detectMimeType(content, filename))
    val format       = DocumentFormat.fromMimeType(detectedMime)

    logger.debug(s"Extracting document: $filename (MIME: $detectedMime, format: ${format.name})")

    extractText(content, detectedMime, filename).map { text =>
      ExtractedDocument(
        text = text,
        metadata = Map(
          "filename"   -> filename,
          "mimeType"   -> detectedMime,
          "byteLength" -> content.length.toString
        ),
        format = format
      )
    }
  }

  override def extractFromStream(
    input: InputStream,
    filename: String,
    mimeType: Option[String] = None
  ): Result[ExtractedDocument] =
    // For streams, we need to read into bytes for MIME detection
    // In the future, we could optimize by buffering only what's needed for detection
    Try(input.readAllBytes()) match {
      case Success(bytes) => extract(bytes, filename, mimeType)
      case Failure(ex) =>
        Left(ProcessingError("document-extraction", s"Failed to read input stream: ${ex.getMessage}", Some(ex)))
    }

  override def extractFromPath(path: String): Result[ExtractedDocument] = extractFromFile(normalizePath(path))

  /**
   * [[extractFromPath]] for a file named exactly, with no trimming or unquoting: what the loaders and `FileEmbedder`
   * read, since a file name may end in whitespace (#3027).
   */
  private[llm4s] def extractFromFile(file: File): Result[ExtractedDocument] =
    if (!file.exists() || !file.isFile)
      Left(
        ProcessingError(
          "document-extraction",
          s"File not found or not a regular file: ${file.getPath} " +
            s"(exists=${file.exists()}, isFile=${file.isFile}, isDirectory=${file.isDirectory})"
        )
      )
    else if (file.length() > MaxFileBytes)
      Left(
        ProcessingError(
          "document-extraction",
          s"'${file.getPath}' is ${file.length()} bytes, over the ${MaxFileBytes}-byte limit: not read"
        )
      )
    else
      Try(Files.readAllBytes(file.toPath)) match {
        case Success(bytes) => extract(bytes, file.getName)
        case Failure(ex) =>
          logger.error(s"Failed to read ${file.getPath}: ${ex.getMessage}", ex)
          Left(
            ProcessingError("document-extraction", s"Failed to read '${file.getPath}': ${ex.getMessage}", Some(ex))
          )
      }

  override def detectMimeType(content: Array[Byte], filename: String): String =
    tika.detect(content, filename)

  /** Detect the MIME type of a file on disk, from its content and name. */
  def detectMimeType(file: File): String =
    Try(tika.detect(file)).getOrElse("application/octet-stream")

  /**
   * PDF, DOCX, text, HTML, XML and JSON, and any document format a Tika parser module on the classpath reads (#3013).
   * Images, audio and video are not documents here, whatever parser is present: they are media (`MediaExtractor`).
   */
  override def canExtract(mimeType: String): Boolean = {
    val mime = mimeType.toLowerCase(java.util.Locale.ROOT)
    mime == PdfMime ||
    mime == DocxMime ||
    mime.startsWith("text/") ||
    mime == "application/json" ||
    mime == "application/xml" ||
    (!isMedia(mime) && hasTikaParser(mime))
  }

  /**
   * Resolve a user-supplied path, tolerating the whitespace and quoting that comes with
   * paths pasted from a shell or typed at a prompt.
   */
  private[llm4s] def normalizePath(raw: String): File = {
    val trimmed = raw.trim
    val unquoted =
      if (trimmed.length >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\""))
        trimmed.substring(1, trimmed.length - 1)
      else if (trimmed.length >= 2 && trimmed.startsWith("'") && trimmed.endsWith("'"))
        trimmed.substring(1, trimmed.length - 1)
      else trimmed
    new File(unquoted).getAbsoluteFile
  }

  private def extractText(content: Array[Byte], mimeType: String, filename: String): Result[String] =
    (mimeType match {
      case PdfMime =>
        extractPDF(content, filename)

      case DocxMime =>
        extractDocx(content, filename)

      case mt if mt.startsWith("text/html") || mt == "application/xhtml+xml" =>
        // the text of the page, not its markup, scripts and styles (#3013)
        extractPlainText(content, filename, mt).map(html =>
          org.llm4s.rag.loader.internal.HtmlContentExtractor.extract(html, "").content
        )

      case mt if mt.startsWith("text/") =>
        // a text file is its content as written, a final newline included
        extractPlainText(content, filename, mt)

      case "application/json" | "application/xml" =>
        extractPlainText(content, filename, mimeType)

      case _ =>
        // a parser module the application added, if it has one for this format
        extractWithTika(content, filename, mimeType)
    }).map(text => if (isDerived(mimeType)) text.stripTrailing else text)

  /**
   * A format whose text an extractor derives (PDF, Word, HTML, anything through Tika), as opposed to a text file read
   * as it is: its trailing whitespace is the extractor's (PDFBox and POI end with a line break), not the document's,
   * so every derived format ends at its last character.
   */
  private def isDerived(mimeType: String): Boolean =
    mimeType.startsWith("text/html") || mimeType == "application/xhtml+xml" ||
      !(mimeType.startsWith("text/") || mimeType == "application/json" || mimeType == "application/xml")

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

  /** `content` as text, in the charset its byte-order mark or `mimeType` names, else UTF-8 (#3013). */
  private def extractPlainText(content: Array[Byte], filename: String, mimeType: String): Result[String] =
    Try(org.llm4s.rag.loader.internal.TextDecoding.decode(content, mimeType)) match {
      case Success(text) =>
        logger.debug(s"Plain text extraction successful for $filename: ${text.length} characters")
        Right(text)
      case Failure(ex) =>
        logger.error(s"Plain text extraction failed for $filename: ${ex.getMessage}", ex)
        Left(ProcessingError("text-extraction", s"Failed to read text from '$filename': ${ex.getMessage}", Some(ex)))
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
