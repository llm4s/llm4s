package org.llm4s.extract

import org.llm4s.error.ProcessingError
import org.llm4s.types.Result
import org.slf4j.LoggerFactory

import java.io.{ File, InputStream }
import java.nio.file.Files
import java.util.ServiceLoader
import scala.util.{ Failure, Success, Try, Using }
import scala.util.control.NonFatal

/**
 * Extracted document content with metadata.
 *
 * Represents the result of extracting text from a document,
 * including any metadata that could be extracted (title, author, etc.)
 *
 * @param text The extracted text content
 * @param metadata Document metadata (title, author, pageCount, etc.)
 * @param format The detected document format
 */
final case class ExtractedDocument(
  text: String,
  metadata: Map[String, String] = Map.empty,
  format: DocumentFormat = DocumentFormat.Unknown
)

/**
 * Supported document formats for extraction.
 */
sealed trait DocumentFormat {
  def name: String
}

object DocumentFormat {
  case object PlainText extends DocumentFormat { val name = "text/plain"      }
  case object Markdown  extends DocumentFormat { val name = "text/markdown"   }
  case object PDF       extends DocumentFormat { val name = "application/pdf" }
  case object DOCX extends DocumentFormat {
    val name = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
  }
  case object DOC     extends DocumentFormat { val name = "application/msword"       }
  case object HTML    extends DocumentFormat { val name = "text/html"                }
  case object JSON    extends DocumentFormat { val name = "application/json"         }
  case object XML     extends DocumentFormat { val name = "application/xml"          }
  case object CSV     extends DocumentFormat { val name = "text/csv"                 }
  case object Unknown extends DocumentFormat { val name = "application/octet-stream" }

  /** `mimeType` in lower case without its parameters: `Text/HTML; charset=utf-8` is `text/html`. */
  private[llm4s] def baseMimeType(mimeType: String): String =
    mimeType.toLowerCase(java.util.Locale.ROOT).takeWhile(_ != ';').trim

  /**
   * Get DocumentFormat from MIME type string.
   */
  def fromMimeType(mimeType: String): DocumentFormat = baseMimeType(mimeType) match {
    case "application/pdf"                                                         => PDF
    case "application/vnd.openxmlformats-officedocument.wordprocessingml.document" => DOCX
    case "application/msword"                                                      => DOC
    case "text/html"                                                               => HTML
    case "application/json"                                                        => JSON
    case "application/xml" | "text/xml"                                            => XML
    case "text/csv"                                                                => CSV
    case "text/markdown"                                                           => Markdown
    case mt if mt.startsWith("text/")                                              => PlainText
    case _                                                                         => Unknown
  }

  /**
   * Get DocumentFormat from file extension.
   */
  def fromExtension(filename: String): DocumentFormat = {
    val ext = filename.lastIndexOf('.') match {
      case -1 => ""
      case i  => filename.substring(i + 1).toLowerCase(java.util.Locale.ROOT)
    }
    ext match {
      case "pdf"             => PDF
      case "docx"            => DOCX
      case "doc"             => DOC
      case "html" | "htm"    => HTML
      case "json"            => JSON
      case "xml"             => XML
      case "csv"             => CSV
      case "md" | "markdown" => Markdown
      case "txt" | "text"    => PlainText
      case _                 => Unknown
    }
  }
}

/**
 * Service for extracting text content from documents.
 *
 * DocumentExtractor is source-agnostic - it works with raw bytes from any source
 * (filesystem, S3, HTTP, database, etc.). This allows the same extraction logic
 * to be used regardless of where the document is stored. [[extractFromPath]] is
 * the one filesystem-aware entry point, provided because loading a local file is
 * common enough that every caller would otherwise write the same three lines.
 *
 * [[DocumentExtractor.default]] reads text files (.txt, .md, .json, .xml, .csv, .html). With `llm4s-rag-documents` on the
 * classpath, as `llm4s-rag` puts it, it is `TikaDocumentExtractor`, which also reads PDF (.pdf) and Word (.docx).
 *
 * Usage:
 * {{{
 * val extractor = DocumentExtractor.default
 *
 * // Extract from bytes (common for S3, HTTP responses)
 * val result = extractor.extract(bytes, "report.pdf")
 *
 * // Extract from stream (for large files)
 * val result = extractor.extractFromStream(inputStream, "report.pdf")
 * }}}
 */
trait DocumentExtractor {

  /**
   * Extract text content from document bytes.
   *
   * @param content Raw document bytes
   * @param filename Filename for type detection (e.g., "report.pdf").
   *                 Used to detect format if mimeType is not provided.
   * @param mimeType Optional MIME type override. If provided, skips detection.
   * @return Extracted document with text, metadata, and detected format
   */
  def extract(
    content: Array[Byte],
    filename: String,
    mimeType: Option[String] = None
  ): Result[ExtractedDocument]

  /**
   * Extract text content from an InputStream.
   *
   * Use this for large files to avoid loading the entire content into memory.
   * The caller is responsible for closing the stream after this method returns.
   *
   * @param input InputStream to read from
   * @param filename Filename for type detection
   * @param mimeType Optional MIME type override
   * @return Extracted document with text, metadata, and detected format
   */
  def extractFromStream(
    input: InputStream,
    filename: String,
    mimeType: Option[String] = None
  ): Result[ExtractedDocument]

  /**
   * Extract text content from a file on the local filesystem.
   *
   * Surrounding whitespace and a single pair of matching quotes are stripped from
   * `path` before it is resolved, so paths pasted from a shell or a prompt work.
   *
   * @param path Path to the file to read
   * @return Extracted document with text, metadata, and detected format
   */
  def extractFromPath(path: String): Result[ExtractedDocument]

  /**
   * Detect the MIME type of document content.
   *
   * @param content Raw document bytes (only first few KB are needed)
   * @param filename Filename hint for detection
   * @return Detected MIME type string
   */
  def detectMimeType(content: Array[Byte], filename: String): String

  /** Detect the MIME type of a file on disk, from its content and name. */
  def detectMimeType(file: File): String =
    Try(Using.resource(Files.newInputStream(file.toPath))(_.readNBytes(64 * 1024)))
      .map(detectMimeType(_, file.getName))
      .getOrElse(DocumentFormat.Unknown.name)

  /**
   * Check if a MIME type can be extracted to text.
   *
   * @param mimeType The MIME type to check
   * @return true if this extractor can handle the MIME type
   */
  def canExtract(mimeType: String): Boolean
}

object DocumentExtractor {

  private val logger = LoggerFactory.getLogger(classOf[DocumentExtractor])

  /** The largest file read from disk: 256 MiB. A larger one is refused before it is read (#3012). */
  val MaxFileBytes: Long = 256L * 1024 * 1024

  /**
   * The extractor the loaders and `RAG.ingestBytes` use: `TikaDocumentExtractor` when `llm4s-rag-documents` is on the
   * classpath, else one that reads text, HTML, XML and JSON and refuses any other format with an error that names that
   * module. Looked up once.
   */
  lazy val default: DocumentExtractor =
    Seq(Option(Thread.currentThread().getContextClassLoader), Option(getClass.getClassLoader)).flatten.distinct
      .flatMap(discover)
      .headOption
      .getOrElse(TextDocumentExtractor)

  /** The first extractor registered on `loader` that loads: an entry that does not is logged and passed over. */
  private[extract] def discover(loader: ClassLoader): Option[DocumentExtractor] = {
    val entries = ServiceLoader.load(classOf[DocumentExtractorProvider], loader).iterator()
    // bounded: an iterator that cannot read the classpath at all fails the same way on every call
    Iterator.continually(nextOf(entries)).take(100).collectFirst { case Some(found) => found }.flatten
  }

  // scalafix:off DisableSyntax.NoKeywordCatch
  // `Try` lets a `LinkageError` through, which a module built against another llm4s throws
  /** `None` for an entry that does not load, `Some(None)` after the last one. */
  private def nextOf(entries: java.util.Iterator[DocumentExtractorProvider]): Option[Option[DocumentExtractor]] =
    try Some(Option.when(entries.hasNext)(entries.next().extractor))
    catch {
      case e @ (_: LinkageError | NonFatal(_)) =>
        logger.warn(s"A document extractor on the classpath cannot be loaded, so it is not used: $e")
        None
    }
  // scalafix:on DisableSyntax.NoKeywordCatch

  /**
   * `extractFromPath` for a file named exactly, with no trimming or unquoting: what the loaders and `FileEmbedder`
   * read, since a file name may end in whitespace (#3027).
   */
  private[llm4s] def extractFromFile(file: File, extractor: DocumentExtractor = default): Result[ExtractedDocument] =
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
        case Success(bytes) => extractor.extract(bytes, file.getName)
        case Failure(ex) =>
          logger.error(s"Failed to read ${file.getPath}: ${ex.getMessage}", ex)
          Left(
            ProcessingError("document-extraction", s"Failed to read '${file.getPath}': ${ex.getMessage}", Some(ex))
          )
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
}
