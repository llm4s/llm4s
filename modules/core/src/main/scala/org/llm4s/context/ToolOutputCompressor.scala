package org.llm4s.context

import org.llm4s.annotation.Experimental
import java.util.Locale
import org.llm4s.error.ContextError
import org.llm4s.llmconnect.model.{ ContentPart, Message, ToolMessage }
import org.llm4s.types.{ ArtifactKey, ContentSize, Result }
import org.llm4s.util.{ BoundedJson, CodePointBoundary }
import org.slf4j.LoggerFactory
import upickle.core.BufferedValue

import scala.collection.mutable
import scala.util.Try

/**
 * Handles intelligent compression and externalization of tool outputs.
 *
 * Tool outputs (from function calls, API responses, file reads) can be very large
 * and quickly consume the context window. This compressor applies content-aware
 * strategies to reduce their size while preserving essential information.
 *
 * ==Content Type Detection==
 *
 * The compressor automatically detects content types:
 *
 *  - '''JSON/YAML''': Removes null values, empty strings, truncates large arrays; numbers keep every digit
 *  - '''Logs''': Keeps head/tail, collapses repeated lines
 *  - '''Errors''': Preserves error message and top stack frames
 *  - '''Binary''': a `data:` URI, a run of base64, or text that is mostly control characters; externalized
 *    when it is over 2KB and there is a store, otherwise left as it is
 *  - '''Text''': Generic word-based truncation
 *
 * ==Size Thresholds==
 *
 * Content is processed based on size:
 *  - '''< 2KB''': Kept as-is (no compression)
 *  - '''2KB - 8KB''': Inline compression (type-specific)
 *  - '''> 8KB''': Externalized to [[ArtifactStore]] with content pointer; compressed inline instead when
 *    there is no store (see [[DeterministicCompressor.compressToCap]])
 *
 * ==Externalization==
 *
 * Large content is stored in an [[ArtifactStore]] and replaced with a pointer:
 * {{{
 * [EXTERNALIZED: abc123... | JSON | JSON object with 42 fields, 15234 bytes]
 * }}}
 *
 * The original content can be retrieved using the artifact key.
 *
 * @see [[ArtifactStore]] for content storage interface
 * @see [[DeterministicCompressor]] which uses this for the tool compaction phase
 */
@Experimental
object ToolOutputCompressor {
  private val logger = LoggerFactory.getLogger(getClass)

  /** Content larger than this is externalized to artifact storage (default: 8KB) */
  private val DefaultExternalizationThreshold: Long = 8192L

  /** Content larger than this but under externalization threshold gets inline compression (2KB) */
  private val MaxInlineToolOutput = 2048L

  /**
   * Compress tool messages using externalization and schema-aware strategies.
   *
   * Processes all ToolMessage instances in the sequence, leaving other message
   * types unchanged. Each tool message is analyzed for content type and size,
   * then compressed or externalized accordingly.
   *
   * @param messages The messages to process
   * @param artifactStore Storage for externalized content
   * @param threshold Size threshold for externalization (default: 8KB)
   * @return Processed messages with compressed tool outputs
   */
  def compressToolOutputs(
    messages: Seq[Message],
    artifactStore: ArtifactStore,
    threshold: Long = DefaultExternalizationThreshold
  ): Result[Seq[Message]] =
    compress(messages, Some(artifactStore), threshold)

  /**
   * As [[compressToolOutputs]], with `artifactStore` optional: without one nothing is externalized, since a pointer
   * to content nobody kept could never be resolved. Over-threshold text is compressed inline instead, and binary
   * content is left as it is.
   */
  private[context] def compress(
    messages: Seq[Message],
    artifactStore: Option[ArtifactStore],
    threshold: Long = DefaultExternalizationThreshold
  ): Result[Seq[Message]] = {
    val processed = messages.map {
      case tool: ToolMessage => compressToolMessage(tool, artifactStore, threshold)
      case other             => Right(other)
    }

    // Collect any errors and successful results
    val errors    = processed.collect { case Left(error) => error }
    val successes = processed.collect { case Right(msg) => msg }

    errors match {
      case Nil  => Right(successes)
      case errs => Left(errs.head) // Return first error
    }
  }

  /**
   * The thresholds apply to the result's text in total, so text split across parts cannot slip under them.
   *
   *  - One text part is compressed as it always was: externalized over `threshold`, compressed inline over
   *    `MaxInlineToolOutput`.
   *  - Several text parts over `MaxInlineToolOutput` are compressed each in place, by its own content type, so each
   *    text stays beside the media it describes. When they are still over the bound - or over `threshold` to begin
   *    with - their text is externalized together, as one artifact (each part marked by its position), and the
   *    first text part becomes its one pointer: the result's text is then one pointer, whatever the number of parts.
   *    Media parts are kept, in place.
   */
  private def compressToolMessage(
    message: ToolMessage,
    store: Option[ArtifactStore],
    threshold: Long
  ): Result[Message] = {
    val texts                        = message.parts.collect { case ContentPart.Text(t) => t }
    def bytes(ts: Seq[String]): Long = ts.map(t => ContentSize.fromString(t).asBytes).sum
    val total                        = bytes(texts)

    def rewriteEach(f: String => Result[String]): Result[Vector[ContentPart]] =
      message.parts.foldLeft[Result[Vector[ContentPart]]](Right(Vector.empty)) { (acc, part) =>
        acc.flatMap { done =>
          part match {
            case ContentPart.Text(text) => f(text).map(t => done :+ ContentPart.Text(t))
            case media                  => Right(done :+ media)
          }
        }
      }

    // all the text as one artifact; the first text part its pointer, the other text parts gone, the media in place
    def externalizeTogether(artifactStore: ArtifactStore): Result[Vector[ContentPart]] = {
      val joined = texts.zipWithIndex.map { case (t, i) => s"[text part ${i + 1}]\n$t" }.mkString("\n\n")
      externalizeToolOutput(joined, artifactStore, detectContentType(joined)).map { pointer =>
        val first = message.parts.indexWhere(_.isInstanceOf[ContentPart.Text])
        message.parts.zipWithIndex.collect {
          case (_: ContentPart.Text, `first`)           => ContentPart.Text(pointer)
          case (media, _) if ContentPart.isMedia(media) => media
        }.toVector
      }
    }

    def externalizeEach(artifactStore: ArtifactStore): Result[Vector[ContentPart]] =
      rewriteEach(text => externalizeToolOutput(text, artifactStore, detectContentType(text)))
    def inline: Result[Vector[ContentPart]] =
      rewriteEach(text => compressInlineContent(text, detectContentType(text), threshold))
    val binary = texts.size == 1 && detectContentType(texts.head) == "binary"

    val rewritten: Option[Result[Vector[ContentPart]]] =
      if (texts.size <= 1) (total, store) match {
        // binary content is never cut: it is stored whole, or left as it is
        case (size, Some(s)) if binary && size > MaxInlineToolOutput => Some(externalizeEach(s))
        case _ if binary                                             => None
        case (size, Some(s)) if size > threshold                     => Some(externalizeEach(s))
        case (size, _) if size > MaxInlineToolOutput                 => Some(inline)
        case _                                                       => None
      }
      else
        (total, store) match {
          case (size, Some(s)) if size > threshold => Some(externalizeTogether(s))
          case (size, _) if size > MaxInlineToolOutput =>
            Some(inline.flatMap { parts =>
              store match {
                case Some(s) if bytes(parts.collect { case ContentPart.Text(t) => t }) > MaxInlineToolOutput =>
                  externalizeTogether(s)
                case _ => Right(parts)
              }
            })
          case _ => None
        }
    rewritten.fold[Result[Message]](Right(message))(_.map(message.withParts))
  }

  private def externalizeToolOutput(
    content: String,
    artifactStore: ArtifactStore,
    contentType: String
  ): Result[String] = {
    val key     = ArtifactKey.fromContent(content)
    val summary = generateContentSummary(content, contentType)

    for {
      _ <- artifactStore.store(key, content).left.map { error =>
        ContextError.artifactStoreFailed("store", key.asString, error.message)
      }
      externalizedInfo = ExternalizedContent(key, contentType, summary)
    } yield createContentPointer(externalizedInfo)
  }

  private def compressInlineContent(content: String, contentType: String, threshold: Long): Result[String] =
    contentType match {
      case "json"          => compressStructuredData(content)
      case "log" | "trace" => compressLogContent(content).flatMap(cutIfUntouched(content, _, threshold))
      case "error"         => compressErrorContent(content).flatMap(cutIfUntouched(content, _, threshold))
      case "binary"        => Right(content) // never cut: it would be useless, and nothing could restore it
      case _               => compressGenericText(content)
    }

  /**
   * The log and error compressors keep a log of few lines, or a trace of few frames, whole. Text is classed as a log or
   * an error by a word it contains ("INFO ", "Exception", ...), so a web page or document that only mentions one would
   * be kept whole at any size: one the compressor left untouched that is over `threshold` is cut as text instead (#4143).
   */
  private def cutIfUntouched(content: String, compressed: String, threshold: Long): Result[String] =
    if (compressed == content && ContentSize.fromString(content).asBytes > threshold) compressGenericText(content)
    else Right(compressed)

  /** The fewest characters a run of base64 needs before it counts as binary. */
  private val MinBase64Run = 256

  /** The narrowest line base64 is taken to be wrapped at: PEM wraps at 64 characters and MIME at 76. */
  private val MinBase64LineWidth = 60

  /**
   * Whether `content` is binary: a base64 `data:` URI, a run of at least [[MinBase64Run]] base64 characters with
   * no spaces, or text more than a tenth of which is control characters. Mentioning the word "base64" is not enough
   * (#2817). The run may be wrapped over lines, but only as an encoder wraps it (see [[isWrappedBase64]]): a list of
   * names, numbers or hashes, one per line, is made of the same characters and is text (#4442).
   */
  private[context] def looksBinary(content: String): Boolean = {
    val trimmed = content.trim
    def isBase64Char(c: Char) =
      (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || "+/=-_".indexOf(c.toInt) >= 0
    def dataUri = trimmed.startsWith("data:") && trimmed.indexOf(";base64,") > 0
    def base64Run = {
      val body = trimmed.filterNot(c => c == '\n' || c == '\r')
      body.length >= MinBase64Run && body.forall(isBase64Char) && isWrappedBase64(trimmed.linesIterator.toVector)
    }
    def controlHeavy = {
      val control =
        trimmed.count(c => (Character.isISOControl(c) && c != '\n' && c != '\r' && c != '\t') || c == '\uFFFD')
      trimmed.nonEmpty && control * 10 > trimmed.length
    }
    dataUri || base64Run || controlHeavy
  }

  /**
   * Whether `lines`, all of base64 characters, are one encoded value: a single line, or lines wrapped at one width of
   * at least [[MinBase64LineWidth]], the last one possibly shorter. Padding ends the value, so `=` before the last
   * line means a list of values, and lines of hex digits alone are a list of checksums.
   */
  private def isWrappedBase64(lines: Vector[String]): Boolean =
    lines.sizeIs <= 1 || {
      val width = lines.head.length
      width >= MinBase64LineWidth &&
      lines.init.forall(line => line.length == width && !line.contains('=')) &&
      lines.last.length <= width &&
      lines.exists(_.exists(c => Character.digit(c, 16) < 0))
    }

  private def detectContentType(content: String): String = {
    val trimmed = content.trim

    trimmed match {
      case c if looksBinary(c)                                                             => "binary"
      case c if c.startsWith("{") && c.endsWith("}")                                       => "json"
      case c if c.startsWith("[") && c.endsWith("]")                                       => "json"
      case c if c.contains("ERROR:") || c.contains("Exception") || c.contains("Traceback") => "error"
      case c if c.contains("INFO ") || c.contains("DEBUG ") || c.contains("WARN ")         => "log"
      case _                                                                               => "text"
    }
  }

  private def compressStructuredData(content: String): Result[String] =
    parseJsonSafely(content) match {
      case Right(json) =>
        Right(BufferedValue.transform(compressJsonRecursively(json), ujson.StringRenderer()).toString)
      case Left(_) =>
        logger.debug("Content is not valid JSON, applying generic text compression")
        compressGenericText(content)
    }

  // A tool result is untrusted: one nested more than `MaxJsonDepth` levels deep is refused before it is parsed, as
  // `compressJsonRecursively` and the renderer recurse once per level (#1562), and is then compressed as text like
  // any other content that is not JSON. The limit is half `BoundedJson.MaxDepth`: the renderer of a `BufferedValue`
  // alone overflows a 1 MB stack near 480 levels before the JIT has compiled it. It is parsed into a `BufferedValue`, which holds each number as it was
  // written: a `ujson.Value` holds a `Double`, and an id over 2^53 read into one comes back as another id.
  /** The deepest nesting compressed as JSON; anything deeper is compressed as text. */
  private[context] val MaxJsonDepth: Int = 256

  private def parseJsonSafely(content: String): Result[BufferedValue] =
    (if (BoundedJson.exceedsDepth(content, MaxJsonDepth)) Left(BoundedJson.tooDeep(MaxJsonDepth))
     else Try(ujson.transform(content, BufferedValue.Builder)).toEither).left
      .map(_ => ContextError.schemaCompressionFailed("ToolOutputCompressor", "Failed to parse JSON content"))

  /** Drops empty fields and the middle of long arrays; every value kept is as it was written, and in its place. */
  private def compressJsonRecursively(value: BufferedValue): BufferedValue = value match {
    case BufferedValue.Obj(fields, jsonableKeys, index) =>
      // the last occurrence of a repeated key counts, as it does for a `ujson.Value`. A java.util.LinkedHashMap, as
      // ujson uses: its buckets turn into trees, so keys of one hash code (the output is untrusted) stay cheap
      val distinct = new java.util.LinkedHashMap[String, (BufferedValue, BufferedValue)]()
      fields.foreach { case (key, field) => distinct.put(keyText(key), (key, field)) }
      val kept = mutable.ArrayBuffer.empty[(BufferedValue, BufferedValue)]
      distinct.values.forEach { case (key, field) =>
        if (!isEmptyField(field)) kept += key -> compressJsonRecursively(field)
      }
      BufferedValue.Obj(kept, jsonableKeys, index)

    case BufferedValue.Arr(items, index) if items.length > 20 =>
      // Cap large arrays: head 10 + tail 10 + count marker
      val head    = items.take(10).map(compressJsonRecursively)
      val tail    = items.takeRight(10).map(compressJsonRecursively)
      val skipped = items.length - 20

      val marker = BufferedValue.Str(s"...[+$skipped items]...", index)
      BufferedValue.Arr((head :+ marker) ++ tail, index)

    case BufferedValue.Arr(items, index) => BufferedValue.Arr(items.map(compressJsonRecursively), index)

    case other => other
  }

  /** Null, an empty string or an empty array. */
  private def isEmptyField(value: BufferedValue): Boolean = value match {
    case BufferedValue.Null(_)       => true
    case BufferedValue.Str(text, _)  => text.length == 0
    case BufferedValue.Arr(items, _) => items.isEmpty
    case _                           => false
  }

  private def keyText(key: BufferedValue): String = key match {
    case BufferedValue.Str(text, _) => text.toString
    case other                      => other.toString
  }

  private def compressLogContent(content: String): Result[String] = {
    val lines = content.split("\n")

    lines.length match {
      case n if n <= 120 => Right(content) // Keep short logs as-is
      case n =>
        val head    = lines.take(80)
        val tail    = lines.takeRight(40)
        val skipped = n - 120

        val compressed = head ++
          Seq(s"... [collapsed $skipped repeated/verbose log lines] ...") ++
          tail

        // Collapse repeated lines
        Right(collapseRepeatedLines(compressed.toIndexedSeq).mkString("\n"))
    }
  }

  private def compressErrorContent(content: String): Result[String] = {
    val lines = content.split("\n")

    // Extract error type and message (first few lines)
    val errorHeader = lines.take(3).mkString("\n")

    // Find stack trace portion
    def isFrame(line: String) = line.trim.startsWith("at ") || line.contains(".java:") || line.contains(".scala:")
    val body                  = lines.drop(3).toVector
    val frames                = body.indices.filter(i => isFrame(body(i)))

    frames.length match {
      case n if n <= 10 => Right(content) // Keep short stacks as-is
      case _ =>
        val topFrames = frames.take(10)
        // A chained exception's "Caused by:" line names the root cause, usually the most useful line of the trace: each
        // one is kept wherever it sits, with the frame that throws it, and every kept line stays in its original order
        // (#4146)
        val causes       = body.indices.filter(i => body(i).trim.startsWith("Caused by:"))
        val causeFrames  = causes.map(_ + 1).filter(i => i < body.length && isFrame(body(i)))
        val keptIndices  = (topFrames ++ causes ++ causeFrames).distinct.sorted
        val skippedCount = frames.length - keptIndices.count(i => isFrame(body(i)))
        val marker       = s"... [+$skippedCount additional stack frames] ..."
        val (head, tail) = keptIndices.span(_ <= topFrames.last)
        val kept         = head.map(body) ++ (if (skippedCount > 0) marker +: tail.map(body) else tail.map(body))

        Right((errorHeader +: kept).mkString("\n"))
    }
  }

  /**
   * Text over 1000 characters keeps its start and its end: the first 50 and the last 20 words, with a marker counting
   * the words left out. With 70 words or fewer the two ends would overlap (minified code, a long token), and when the
   * words left out are too short to pay for the marker the summary would be longer, so then it keeps the first 500
   * and the last 200 characters instead, with `[+N characters]` counting the UTF-16 characters between them. Either
   * way the result is shorter than the input (#3628).
   */
  private def compressGenericText(content: String): Result[String] =
    content.length match {
      case len if len <= 1000 => Right(content)
      case _ =>
        val words = content.split("\\s+")
        lazy val byWords =
          words.take(50).mkString(" ") + s" ... [+${words.length - 70} words] ... " + words.takeRight(20).mkString(" ")
        if (words.length > 70 && byWords.length < content.length) Right(byWords)
        else {
          val headEnd   = CodePointBoundary.floor(content, 500)
          val tailStart = CodePointBoundary.floor(content, content.length - 200)
          Right(
            content.substring(0, headEnd) +
              s" ... [+${tailStart - headEnd} characters] ... " +
              content.substring(tailStart)
          )
        }
    }

  /**
   * Collapses each run of identical lines into one line, written `line ×count` when the run is longer than one. The
   * count is carried in the fold, never read back from the text, which may itself contain `×` (#3626).
   */
  private def collapseRepeatedLines(lines: Seq[String]): Seq[String] = {
    def written(line: String, count: Int): String = if (count > 1) s"$line ×$count" else line

    val (current, collapsed) = lines.foldLeft((Option.empty[(String, Int)], Vector.empty[String])) {
      case ((Some((prev, count)), acc), line) if prev == line => (Some((prev, count + 1)), acc)
      case ((Some((prev, count)), acc), line)                 => (Some((line, 1)), acc :+ written(prev, count))
      case ((None, acc), line)                                => (Some((line, 1)), acc)
    }

    current.fold(collapsed) { case (line, count) => collapsed :+ written(line, count) }
  }

  private def generateContentSummary(content: String, contentType: String): String = {
    val size = content.length
    contentType match {
      case "json" =>
        parseJsonSafely(content) match {
          case Right(json) => s"JSON object with ${countJsonFields(json)} fields, $size bytes"
          case Left(_)     => s"JSON-like content, $size bytes"
        }
      case "log" =>
        val lineCount = content.count(_ == '\n') + 1
        s"Log output with $lineCount lines, $size bytes"
      case "error" =>
        val firstLine = content.split("\n").headOption.getOrElse("Error")
        // never cut inside an emoji: the summary goes to the model (#4051)
        val shown = firstLine.substring(0, CodePointBoundary.floor(firstLine, math.min(firstLine.length, 100)))
        s"Error: $shown, $size bytes"
      case _ =>
        s"${contentType.capitalize} content, $size bytes"
    }
  }

  private def countJsonFields(value: BufferedValue): Int = value match {
    case BufferedValue.Obj(fields, _, _) =>
      val keys = new java.util.HashSet[String]()
      fields.foreach((key, _) => keys.add(keyText(key)))
      keys.size
    case BufferedValue.Arr(items, _) => items.length
    case _                           => 1
  }

  private def createContentPointer(externalized: ExternalizedContent): String =
    s"[EXTERNALIZED: ${externalized.key} | ${externalized.contentType.toUpperCase(Locale.ROOT)} | ${externalized.summary}]"
}

/**
 * Storage interface for externalized content.
 *
 * When tool outputs exceed the externalization threshold, they are stored
 * in an ArtifactStore and replaced with content pointers. This allows the
 * conversation to reference the content without including it inline.
 *
 * ==Content-Addressed Storage==
 *
 * Content is stored using content-addressed keys (based on content hash),
 * which enables:
 *  - Deduplication of identical outputs
 *  - Efficient retrieval without scanning
 *  - Immutable content guarantees
 *
 * ==Implementations==
 *
 * Use [[ArtifactStore.inMemory]] for testing and short-lived sessions.
 * For production, implement with persistent storage (database, S3, etc.).
 */
@Experimental
trait ArtifactStore {

  /** Store content under the given key. */
  def store(key: ArtifactKey, content: String): Result[Unit]

  /** Retrieve content by key, returning None if not found. */
  def retrieve(key: ArtifactKey): Result[Option[String]]

  /** Check if content exists for the given key. */
  def exists(key: ArtifactKey): Boolean
}

/**
 * Factory methods for [[ArtifactStore]] implementations.
 */
@Experimental
object ArtifactStore {

  /** Create an in-memory artifact store (suitable for testing). */
  def inMemory(): ArtifactStore = new InMemoryArtifactStore()
}

/**
 * Thread-safe in-memory implementation of [[ArtifactStore]].
 *
 * Uses ConcurrentHashMap for safe concurrent access.
 * Suitable for testing and single-JVM use cases.
 */
private class InMemoryArtifactStore extends ArtifactStore {
  import java.util.concurrent.ConcurrentHashMap

  private val storage = new ConcurrentHashMap[ArtifactKey, String]()

  def store(key: ArtifactKey, content: String): Result[Unit] = {
    storage.put(key, content)
    Right(())
  }

  def retrieve(key: ArtifactKey): Result[Option[String]] =
    Right(Option(storage.get(key)))

  def exists(key: ArtifactKey): Boolean =
    storage.containsKey(key)
}

/** What stands in a conversation for content moved to an [[ArtifactStore]]. */
final private case class ExternalizedContent(key: ArtifactKey, contentType: String, summary: String)
