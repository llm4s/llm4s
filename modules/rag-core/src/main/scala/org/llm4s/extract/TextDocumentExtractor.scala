package org.llm4s.extract

import org.llm4s.error.ProcessingError
import org.llm4s.rag.loader.internal.{ HtmlContentExtractor, TextDecoding }
import org.llm4s.types.Result
import org.slf4j.LoggerFactory

import java.io.InputStream
import java.net.URLConnection
import java.util.Locale
import scala.util.{ Failure, Success, Try }

/** A [[DocumentExtractor]] written as one function, from the bytes and MIME type to the text. */
private[llm4s] trait BytesDocumentExtractor extends DocumentExtractor {

  protected val logger = LoggerFactory.getLogger(getClass)

  protected def extractText(content: Array[Byte], mimeType: String, filename: String): Result[String]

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

  override def extractFromPath(path: String): Result[ExtractedDocument] =
    DocumentExtractor.extractFromFile(DocumentExtractor.normalizePath(path), this)
}

/**
 * Text, HTML (as its text), XML and JSON, with no parsing library but jsoup: what `llm4s-rag-core` reads on its own
 * (#4300). `TikaDocumentExtractor`, in `llm4s-rag-documents`, reads these through it and adds the binary formats.
 */
private[llm4s] object TextDocumentExtractor extends BytesDocumentExtractor {

  override def canExtract(mimeType: String): Boolean = {
    val mime = DocumentFormat.baseMimeType(mimeType)
    mime.startsWith("text/") || Set("application/json", "application/xml", "application/xhtml+xml")(mime)
  }

  /** The text of a format read here, or `None` for any other. */
  def textOf(content: Array[Byte], mimeType: String, filename: String): Option[Result[String]] = {
    val mime = DocumentFormat.baseMimeType(mimeType)
    if (mime == "text/html" || mime == "application/xhtml+xml")
      // the text of the page, not its markup, scripts and styles (#3013); its trailing whitespace is the extractor's
      Some(
        decode(content, filename, mimeType).map(html => HtmlContentExtractor.extract(html, "").content.stripTrailing)
      )
    else if (canExtract(mime))
      // a text file is its content as written, a final newline included
      Some(decode(content, filename, mimeType))
    else None
  }

  override protected def extractText(content: Array[Byte], mimeType: String, filename: String): Result[String] =
    textOf(content, mimeType, filename).getOrElse(
      Left(
        ProcessingError(
          "unsupported-format",
          s"'$filename' is $mimeType, which llm4s-rag-core does not read: it reads HTML, XML, JSON and text. For PDF, " +
            "Word and other documents add llm4s-rag-documents to your build (llm4s-rag includes it)",
          None
        )
      )
    )

  /** `content` as text, in the charset its byte-order mark or `mimeType` names, else UTF-8 (#3013). */
  private def decode(content: Array[Byte], filename: String, mimeType: String): Result[String] =
    Try(TextDecoding.decode(content, mimeType)) match {
      case Success(text) =>
        logger.debug(s"Plain text extraction successful for $filename: ${text.length} characters")
        Right(text)
      case Failure(ex) =>
        logger.error(s"Plain text extraction failed for $filename: ${ex.getMessage}", ex)
        Left(ProcessingError("text-extraction", s"Failed to read text from '$filename': ${ex.getMessage}", Some(ex)))
    }

  override def detectMimeType(content: Array[Byte], filename: String): String = {
    val head = content.take(8192)
    // a UTF-8 byte-order mark, as ISO-8859-1 reads it, would hide what the content starts with
    val start = new String(head.take(256), java.nio.charset.StandardCharsets.ISO_8859_1)
      .stripPrefix("\u00ef\u00bb\u00bf")
      .trim
      .toLowerCase(Locale.ROOT)
    val guessed = Try(Option(URLConnection.guessContentTypeFromName(filename))).toOption.flatten
    val isMedia = guessed.exists(g => g.startsWith("image/") || g.startsWith("audio/") || g.startsWith("video/"))
    DocumentFormat.fromExtension(filename) match {
      case _ if start.startsWith("%pdf-") => DocumentFormat.PDF.name
      // printable, so they would pass for text, but markup a parser has to read
      case _ if start.startsWith("{\\rtf")                              => "application/rtf"
      case _ if start.startsWith("%!ps")                                => "application/postscript"
      case DocumentFormat.Unknown if isMedia                            => guessed.mkString
      case DocumentFormat.Unknown if start.startsWith("<!doctype html") => DocumentFormat.HTML.name
      case DocumentFormat.Unknown if start.startsWith("<html")          => DocumentFormat.HTML.name
      case DocumentFormat.Unknown if looksLikeText(head)                => DocumentFormat.PlainText.name
      case DocumentFormat.Unknown => guessed.getOrElse(DocumentFormat.Unknown.name)
      case known                  => known.name
    }
  }

  /** UTF-16 by its byte-order mark, or no control character that text does not have. */
  private def looksLikeText(head: Array[Byte]): Boolean = {
    val utf16 = head.length >= 2 && {
      val bom = ((head(0) & 0xff) << 8) | (head(1) & 0xff)
      bom == 0xfeff || bom == 0xfffe
    }
    utf16 || !head.exists(b => b >= 0 && b < 0x20 && !(b >= 0x07 && b <= 0x0d) && b != 0x1b)
  }
}
