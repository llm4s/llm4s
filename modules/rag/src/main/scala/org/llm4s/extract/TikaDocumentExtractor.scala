package org.llm4s.extract

import org.apache.pdfbox.Loader
import org.apache.pdfbox.text.PDFTextStripper
import org.apache.poi.xwpf.usermodel.XWPFDocument
import org.apache.tika.Tika
import org.llm4s.error.ProcessingError
import org.llm4s.types.Result
import org.slf4j.LoggerFactory

import java.io.{ ByteArrayInputStream, File, InputStream }
import java.nio.file.Files
import scala.util.{ Failure, Success, Try, Using }

/**
 * The [[DocumentExtractor]] implementation, backed by Apache Tika, PDFBox and POI.
 *
 * Supports:
 *   - PDF documents via Apache PDFBox
 *   - Word documents (.docx) via Apache POI
 *   - Plain text files with UTF-8 encoding
 *   - HTML, XML, JSON via Apache Tika
 *   - Other formats via Tika fallback
 *
 * This object is the single Tika/PDFBox/POI entry point in the library. It replaces both
 * `org.llm4s.extract.TikaDocumentExtractor` and
 * `org.llm4s.llmconnect.extractors.UniversalExtractor`, which were independent
 * implementations of the same job.
 */
object TikaDocumentExtractor extends DocumentExtractor {

  private val logger = LoggerFactory.getLogger(getClass)
  // no 100,000-character cap on what the fallback returns (#3013)
  private val tika = { val t = new Tika(); t.setMaxStringLength(MaxExtractedChars); t }

  /** The most characters one extraction returns. */
  private val MaxExtractedChars: Int = 50 * 1000 * 1000

  /** The largest file `extractFromPath` reads: 256 MiB. A larger one is refused before it is read (#3012). */
  val MaxFileBytes: Long = 256L * 1024 * 1024

  // MIME type constants -- the single source of truth for format dispatch.
  private val PdfMime  = "application/pdf"
  private val DocxMime = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
  private val DocMime  = "application/msword"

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

  override def extractFromPath(path: String): Result[ExtractedDocument] = {
    val file = normalizePath(path)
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
  }

  override def detectMimeType(content: Array[Byte], filename: String): String =
    tika.detect(content, filename)

  /** Detect the MIME type of a file on disk, from its content and name. */
  def detectMimeType(file: File): String =
    Try(tika.detect(file)).getOrElse("application/octet-stream")

  override def canExtract(mimeType: String): Boolean = {
    val mime = mimeType.toLowerCase
    mime == PdfMime ||
    mime == DocxMime ||
    mime == DocMime ||
    mime.startsWith("text/") ||
    mime == "application/json" ||
    mime == "application/xml"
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

      case DocMime =>
        // Legacy .doc format - try Tika
        extractWithTika(content, filename)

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
        // Try Tika as fallback
        extractWithTika(content, filename)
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

  private def extractWithTika(content: Array[Byte], filename: String): Result[String] =
    Try {
      Using.resource(new ByteArrayInputStream(content))(bis => tika.parseToString(bis))
    } match {
      case Success(text) if text.trim.nonEmpty =>
        logger.debug(s"Tika extraction successful for $filename: ${text.length} characters")
        Right(text)
      case Success(_) =>
        // llm4s-rag ships tika-core alone, with no parser modules: a format other than PDF, DOCX, HTML and text has
        // nothing to read it, so this says so rather than leave the reason to guess (#3013)
        logger.warn(s"No text extracted from $filename")
        Left(
          ProcessingError(
            "tika-extraction",
            s"No text extracted from '$filename': llm4s-rag reads PDF, DOCX, HTML, XML, JSON and text; for " +
              "another format add a Tika parser module (tika-parsers-standard-package) to the classpath",
            None
          )
        )
      case Failure(ex) =>
        logger.error(s"Tika extraction failed for $filename: ${ex.getMessage}", ex)
        Left(ProcessingError("tika-extraction", s"Failed to extract text from '$filename': ${ex.getMessage}", Some(ex)))
    }
}
