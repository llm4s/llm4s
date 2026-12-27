package org.llm4s.toolapi.builtin.filesystem

import org.llm4s.toolapi._
import org.llm4s.types.Result
import upickle.default._

import java.io.{ FilterInputStream, InputStream, InputStreamReader }
import java.nio.channels.Channels
import java.nio.charset.{ CharacterCodingException, Charset, CodingErrorAction }
import java.nio.file.{ Files, LinkOption, Path, Paths, StandardOpenOption }
import scala.util.{ Try, Using }

/**
 * Result from reading a file.
 *
 * @param truncated whether `content` is not the rest of the file: `max_lines` stopped it, or the result cap did
 * @param nextOffset where the next page starts, as the `offset` to read it with, when the result cap cut `content`
 *                   (#3273); `None` when this page reaches the end of what was asked for
 */
case class ReadFileResult(
  path: String,
  content: String,
  size: Long,
  lines: Int,
  truncated: Boolean,
  nextOffset: Option[Int] = None
)

object ReadFileResult {
  implicit val readFileResultRW: ReadWriter[ReadFileResult] = macroRW[ReadFileResult]
}

/**
 * Tool for reading file contents.
 *
 * Features:
 * - Configurable size limits
 * - Path restrictions for security
 * - Optional line range (`start_line`, `max_lines`), which can page a file larger than the size limit
 * - A chosen character encoding (`encoding`, default UTF-8; any name `Charset.forName` knows), never detected
 *
 * @example
 * {{{
 * import org.llm4s.toolapi.builtin.filesystem._
 *
 * for {
 *   readTool <- ReadFileTool.createSafe(
 *     FileConfig(maxFileSize = 512 * 1024, allowedPaths = Some(Seq("/home/user/workspace")))
 *   )
 *   registry <- org.llm4s.toolapi.ToolRegistry.of(Seq(readTool))
 * } yield registry
 * }}}
 */
object ReadFileTool {

  private def createSchema = Schema
    .`object`[Map[String, Any]]("File read parameters")
    .withProperty(
      Schema.property(
        "path",
        Schema.string("Absolute path to the file to read")
      )
    )
    .withProperty(
      Schema.property(
        "max_lines",
        Schema.integer(
          "Maximum number of lines to read, at least 1 (optional, reads to the end of the file if not specified)"
        ),
        required = false
      )
    )
    .withProperty(
      Schema.property(
        "start_line",
        Schema.integer(
          "The 1-based line to start reading at (optional, default 1). With start_line or max_lines a page of a " +
            "file larger than the size limit can be read"
        ),
        required = false
      )
    )
    .withProperty(
      Schema.property(
        "offset",
        Schema.integer(
          "Character offset into the text to start from (optional, default 0): a result longer than the tool's " +
            "limit is cut, and its nextOffset is the offset of the next page"
        ),
        required = false
      )
    )
    .withProperty(
      Schema.property(
        "encoding",
        Schema
          .string("Character encoding, any Java charset name such as UTF-8, ISO-8859-1 or UTF-16 (default: UTF-8)"),
        required = false
      )
    )

  /**
   * Create a read file tool with the given configuration, returning a Result for safe error handling.
   *
   * @param maxResultChars the most characters of content one call hands the model (#3273). The text the tool reads
   *                       (the file's lines joined with `\n`, at most `max_lines` of them) is returned from `offset`
   *                       in pages of at most this many characters, never cut inside a surrogate pair: a cut page is
   *                       `truncated` and its `nextOffset` is the `offset` of the next, so successive calls read the
   *                       whole text with no gap or overlap. The default is
   *                       [[org.llm4s.toolapi.builtin.BuiltinTools.DefaultMaxResultChars]]
   */
  def createSafe(
    config: FileConfig = FileConfig(),
    maxResultChars: Int = org.llm4s.toolapi.builtin.BuiltinTools.DefaultMaxResultChars
  ): Result[ToolFunction[ReadFileResult]] =
    ToolBuilder[ReadFileResult](
      name = "read_file",
      description = s"Read the contents of a file. Maximum file size: ${config.maxFileSize / 1024}KB. " +
        s"A result holds at most $maxResultChars characters; when it is cut, `truncated` is true and " +
        "`nextOffset` is the `offset` to read the next page with. " +
        s"Blocked paths: ${config.describedBlockedPaths}. " +
        config.describedAllowedPaths.map(p => s"Allowed paths: $p").getOrElse(""),
      schema = createSchema
    ).withHandler { extractor =>
      for {
        pathStr <- extractor.getString("path")
        // absent or null is the default; a wrong type refuses the call
        maxLines  <- extractor.getOptionalInt("max_lines").flatMap(atLeastOne("max_lines"))
        startLine <- extractor.getOptionalInt("start_line").flatMap(atLeastOne("start_line"))
        encoding  <- extractor.getOptionalString("encoding").map(_.getOrElse("UTF-8"))
        offset    <- extractor.getOptionalInt("offset").map(_.getOrElse(0))
        result    <- readFile(pathStr, maxLines, startLine, encoding, config).left.map(ToolHandlerError.failed)
        page      <- paged(result, offset, maxResultChars).left.map(ToolHandlerError.failed)
      } yield page
    }.build()
      .map(
        org.llm4s.toolapi.builtin.BuiltinToolHints.register(_, org.llm4s.toolapi.builtin.BuiltinToolHints.ReadOnlyLocal)
      )

  /** `value` when it is absent or at least 1; a smaller one is refused, never read as "nothing" (#3056). */
  private def atLeastOne(name: String)(value: Option[Int]): Either[ToolHandlerError, Option[Int]] =
    value match {
      case Some(n) if n < 1 => Left(ToolHandlerError.failed(s"$name must be at least 1, was $n"))
      case other            => Right(other)
    }

  /**
   * The page of `result` from `offset`: at most `maxChars` characters, ending before a high surrogate whose pair
   * would be cut, with `nextOffset` set when more follows. An offset past the end is refused; one inside a surrogate
   * pair is moved back to the pair's start, so a page never starts with a lone low surrogate.
   */
  private[builtin] def paged(result: ReadFileResult, offset: Int, maxChars: Int): Either[String, ReadFileResult] = {
    val text = result.content
    if (offset < 0) Left(s"offset must not be negative, was $offset")
    else if (offset > 0 && offset >= text.length)
      Left(s"offset $offset is past the end of the text, which is ${text.length} characters")
    else {
      val start = if (offset > 0 && Character.isLowSurrogate(text.charAt(offset))) offset - 1 else offset
      val limit = math.max(2, maxChars)
      if (text.length - start <= limit) Right(result.copy(content = text.substring(start)))
      else {
        val cut = start + limit
        val end = if (Character.isHighSurrogate(text.charAt(cut - 1))) cut - 1 else cut
        Right(result.copy(content = text.substring(start, end), truncated = true, nextOffset = Some(end)))
      }
    }
  }

  /**
   * Default read file tool instance, returning a Result for safe error handling.
   */
  val toolSafe: Result[ToolFunction[ReadFileResult]] = createSafe()

  private def readFile(
    pathStr: String,
    maxLines: Option[Int],
    startLine: Option[Int],
    encodingStr: String,
    config: FileConfig
  ): Either[String, ReadFileResult] = {
    val pathResult =
      Try(Paths.get(pathStr).toAbsolutePath.normalize()).toEither.left.map(e => s"Invalid path: ${e.getMessage}")

    pathResult.flatMap { path =>
      // Security checks: the policy judges the real location, and the file is read from that resolved path
      config.resolve(path) match {
        case None =>
          Left(s"Access denied: path '$pathStr' is not allowed")
        case Some(real) =>
          val linkOptions = if (config.followSymlinks) Array.empty[LinkOption] else Array(LinkOption.NOFOLLOW_LINKS)

          if (!Files.exists(path, linkOptions: _*)) {
            Left(s"File not found: $pathStr")
          } else if (!config.followSymlinks && Files.isSymbolicLink(path)) {
            Left(s"Not a regular file: '$pathStr' is a symbolic link, which is not followed (followSymlinks is off)")
          } else if (!Files.isRegularFile(path, linkOptions: _*)) {
            Left(s"Not a regular file: $pathStr")
          } else if (!config.allowHardLinks && PathPolicy.hasOtherHardLinks(real)) {
            // a hard link planted in an allowed directory is a file elsewhere under an allowed name (#3272)
            Left(s"Access denied: '$pathStr' has other hard links, which are refused")
          } else {
            Try(Charset.forName(encodingStr)).toEither.left
              .map(_ => s"Unsupported encoding: $encodingStr")
              .flatMap(charset => readResolved(path, real, charset, startLine, maxLines, config.maxFileSize))
          }
      }
    }
  }

  /**
   * Reads the regular file at `real` (#3056): from one channel opened without following a link, so a link swapped
   * in for the checked file is not read through, and never more of it than needed.
   *
   *  - Without `start_line` or `max_lines`, the whole file is read, and refused once more than `maxFileSize` bytes
   *    have been read, whatever size the file reported when it was opened (a file that grows, or reports 0 and yields
   *    data, is not read in full).
   *  - With either, the lines from `start_line` are read one at a time, at most `max_lines` of them and at most
   *    `maxFileSize` characters, so a page of a file larger than `maxFileSize` can be read (#3065). Lines before
   *    `start_line` are read and dropped, never held. Lines after the page are counted only while no more than
   *    `maxFileSize` bytes have been read; past that, `lines` is the number of the last line read.
   */
  private def readResolved(
    path: Path,
    real: Path,
    charset: Charset,
    startLine: Option[Int],
    maxLines: Option[Int],
    maxFileSize: Long
  ): Either[String, ReadFileResult] =
    Try(Files.newByteChannel(real, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)).toEither.left
      .map(e => s"Failed to read file: ${reason(e)}")
      .flatMap { channel =>
        Try(Using.resource(channel) { ch =>
          val size  = ch.size()
          val paged = startLine.isDefined || maxLines.isDefined
          if (!paged && size > maxFileSize) Left(s"File too large: $size bytes (max: $maxFileSize bytes)")
          else {
            val scan = LineScan.scan(
              Channels.newInputStream(ch),
              charset,
              startLine.getOrElse(1),
              maxLines,
              maxFileSize,
              failOverBytes = !paged
            )
            if (scan.tooLarge)
              Left(s"File too large: more than $maxFileSize bytes were read (max: $maxFileSize bytes)")
            else if (startLine.exists(_ > 1) && scan.complete && startLine.exists(_ > scan.lines))
              Left(s"start_line ${startLine.getOrElse(1)} is past the end of the file, which has ${scan.lines} lines")
            else
              Right(
                ReadFileResult(
                  path = path.toString,
                  content = scan.content.mkString("\n"),
                  size = size,
                  lines = scan.lines,
                  truncated = scan.truncated
                )
              )
          }
        }).toEither.left.map {
          case e: CharacterCodingException =>
            s"Failed to read file: it is not valid ${charset.name} (${e.getClass.getSimpleName})"
          case e => s"Failed to read file: ${reason(e)}"
        }.flatten
      }

  /**
   * A line-by-line read of a stream, split as `Files.readAllLines` splits (`\n`, `\r` and `\r\n` end a line; a
   * final terminator does not start another), holding only the lines asked for.
   */
  private[builtin] object LineScan {

    /**
     * @param content the lines from the start line, at most `maxLines` of them
     * @param lines the lines in the file when `complete`, otherwise the number of the last line read
     * @param complete whether the end of the file was reached
     * @param truncated whether lines (or part of one) follow `content`, or may: true when the read stopped early
     * @param tooLarge whether more than the byte limit was read when that is refused
     */
    final case class Result(
      content: Seq[String],
      lines: Int,
      complete: Boolean,
      truncated: Boolean,
      tooLarge: Boolean
    )

    def scan(
      in: InputStream,
      charset: Charset,
      startLine: Int,
      maxLines: Option[Int],
      maxBytes: Long,
      failOverBytes: Boolean
    ): Result = {
      var bytesRead = 0L
      val counted = new FilterInputStream(in) {
        override def read(): Int = { val b = super.read(); if (b >= 0) bytesRead += 1; b }
        override def read(b: Array[Byte], off: Int, len: Int): Int = {
          val n = super.read(b, off, len); if (n > 0) bytesRead += n; n
        }
      }
      val decoder = charset
        .newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
      val reader    = new InputStreamReader(counted, decoder)
      val buffer    = new Array[Char](8192)
      val content   = scala.collection.mutable.ArrayBuffer.empty[String]
      val current   = new java.lang.StringBuilder
      var linesDone = 0     // lines ended so far
      var inLine    = false
      var afterCR   = false
      var stored    = 0L
      var cut       = false // the character budget stopped the page inside a line
      var tooLarge  = false
      var eof       = false
      var stop      = false
      // in Long: `startLine + max_lines` overflows an Int at max_lines = Int.MaxValue (#3056)
      def wanted(line: Int): Boolean = line >= startLine && maxLines.forall(m => line.toLong < startLine.toLong + m)
      def pageFull: Boolean          = cut || maxLines.exists(m => content.size >= m)
      // A stored line costs its characters and one for its terminator, so a file of empty lines is bounded by the
      // same budget as any other: a line that would pass it is not stored, and the page is cut there.
      // A line the file ends without a terminator costs nothing more: its characters were already charged.
      def endLine(terminated: Boolean = true): Unit = {
        if (wanted(linesDone + 1)) {
          if (terminated && stored >= maxBytes) { cut = true; stop = true }
          else {
            content += current.toString
            current.setLength(0)
            if (terminated) stored += 1
          }
        }
        if (!cut) {
          linesDone += 1
          inLine = false
        }
      }
      while (!stop) {
        val n = reader.read(buffer)
        if (n < 0) { eof = true; stop = true }
        else {
          var i = 0
          while (i < n && !stop) {
            val c = buffer(i)
            if (afterCR && c == '\n') afterCR = false
            else {
              afterCR = false
              if (c == '\n' || c == '\r') { endLine(); afterCR = c == '\r' }
              else {
                inLine = true
                if (wanted(linesDone + 1)) {
                  if (stored >= maxBytes) { cut = true; stop = true }
                  else { current.append(c); stored += 1 }
                }
              }
            }
            i += 1
          }
          if (bytesRead > maxBytes) {
            if (failOverBytes) { tooLarge = true; stop = true }
            else if (pageFull) stop = true
          }
        }
      }
      if (cut) {
        // a cut never ends inside a surrogate pair: a trailing high surrogate goes with the rest of its character
        val end = current.length
        if (end > 0 && Character.isHighSurrogate(current.charAt(end - 1))) current.setLength(end - 1)
        content += current.toString
      } else if (eof && inLine) endLine(terminated = false)
      val lines   = if (inLine && !eof) linesDone + 1 else linesDone
      val pageEnd = startLine.toLong - 1 + content.size
      Result(
        content = content.toSeq,
        lines = lines,
        complete = eof,
        truncated = cut || !eof || lines > pageEnd,
        tooLarge = tooLarge
      )
    }
  }
}
