package org.llm4s.speech.stt

import org.llm4s.types.Result
import org.llm4s.speech.{ AudioInput, CloudSpeechSupport, OptionChecks }
import org.llm4s.error.Safety
import org.llm4s.error.{ CancelledError, ProcessingError }
import org.llm4s.speech.io.AudioDecoding
import org.llm4s.speech.util.CommandRuns
import cats.implicits._

import java.nio.file.{ Files, Path }
import java.io.IOException
import java.util.Comparator
import scala.jdk.CollectionConverters._
import scala.util.{ Try, Using }
import scala.concurrent.duration._
import ujson.Value

/**
 * Speech-to-text through the openai-whisper command-line program (`pip install openai-whisper`); the
 * flags are openai-whisper's (`--output_dir`, `--output_format`, `--initial_prompt`, ...), so
 * whisper.cpp's CLI is not supported.
 *
 * Each call runs the program with `--output_dir` set to a fresh temporary directory and `--verbose
 * False`, reads the transcript from that directory and deletes it: nothing is written into the
 * working directory or beside the input file. `outputFormat` is `txt` or `json` (`json` whenever word
 * timestamps are requested); subtitle formats are refused. A language tag is reduced to its primary
 * language (`en-US` becomes `en`), which is what the program accepts. A failed run reports the exit code
 * and the end of the program's stderr.
 */
final class WhisperSpeechToText(
  command: Seq[String] = Seq("whisper"),
  model: String = "base",
  outputFormat: String = "txt",
  timeout: FiniteDuration = WhisperSpeechToText.DefaultTimeout
) extends SpeechToText {
  override val name: String = "whisper-cli"

  override val supportedFormats: List[String] = List("audio/wav", "audio/mp3", "audio/m4a", "audio/flac", "audio/ogg")

  /** Whether the CLI starts and answers `--help` (within a minute): `false` when it is not installed (#3145). */
  override def isAvailable: Result[Boolean] =
    Right(CommandRuns.run(command :+ "--help", 1.minute).exists(_.exitCode == 0))

  override def transcribe(input: AudioInput, options: STTOptions): Result[Transcription] = {
    val startTime = System.nanoTime()
    val format    = WhisperSpeechToText.effectiveOutputFormat(outputFormat, options)
    for {
      _       <- OptionChecks.stt(options, name, timestamps = true, prompt = true, confidence = true)
      _       <- WhisperSpeechToText.checkOutputFormat(format)
      workDir <- WhisperSpeechToText.createWorkDir()
      // The temporary input and the program's output both live under workDir, which is always removed.
      transcription = {
        val outcome = transcribeIn(workDir, input, options, format, startTime)
        WhisperSpeechToText.deleteRecursively(workDir)
        outcome
      }
      result <- transcription
    } yield result
  }

  private def transcribeIn(
    workDir: Path,
    input: AudioInput,
    options: STTOptions,
    format: String,
    startTime: Long
  ): Result[Transcription] =
    for {
      inputPath <- inputToPath(workDir, input)
      outputDir <- Safety
        .fromTry(Try(Files.createDirectory(workDir.resolve("out"))))
        .left
        .map(_ => ProcessingError.audioValidation("IO error creating the Whisper output directory"))
      args = WhisperSpeechToText.buildArgs(command, model, outputFormat, inputPath, outputDir, options)
      completed <- CommandRuns
        .run(args, timeout)
        .left
        .map {
          // An interrupt stops the program and is a cancellation, not a failed run (design section 4.4).
          case interrupted: InterruptedException => CancelledError("whisper.transcribe", Some(interrupted))
          case t: CommandRuns.TimedOut =>
            ProcessingError.audioValidation(s"Whisper CLI did not finish within ${t.timeout} and was stopped")
          case e: IOException =>
            STTError.EngineNotAvailable(s"Whisper CLI not found or could not be started: ${e.getMessage}")
          case e => ProcessingError.audioValidation(s"Whisper CLI execution failed: ${e.getMessage}")
        }
      _ <-
        if (completed.exitCode == 0) Right(())
        else
          Left(
            ProcessingError.audioValidation(
              s"Whisper CLI exited with code ${completed.exitCode}" + WhisperSpeechToText.stderrSuffix(completed)
            )
          )
      output <- WhisperSpeechToText
        .readCliOutput(outputDir, inputPath, format)
        .toRight(
          ProcessingError.audioValidation(
            s"Whisper CLI wrote no .$format transcript to its --output_dir" + WhisperSpeechToText.stderrSuffix(
              completed
            )
          )
        )
      transcription <- {
        val processingTime = scala.concurrent.duration.Duration.fromNanos(System.nanoTime() - startTime)
        WhisperSpeechToText.toTranscription(output, format, options).map(_.copy(processingTime = Some(processingTime)))
      }
    } yield transcription

  private def inputToPath(workDir: Path, input: AudioInput): Result[Path] =
    input match {
      // Absolute, so a relative name starting with `-` is not read as an option (#3145).
      case AudioInput.FileAudio(path) =>
        Either.cond(
          Files.isRegularFile(path),
          path.toAbsolutePath,
          ProcessingError.audioValidation(s"Audio file not found or not a regular file: $path")
        )
      case other =>
        // Raw PCM gets the WAV header it lacks, so the CLI can read it (#3143).
        AudioDecoding
          .uploadBytes(other)
          .flatMap(bytes => writeInput(workDir, Files.write(workDir.resolve("input.wav"), bytes), "audio"))
    }

  private def writeInput(workDir: Path, write: => Path, what: String): Result[Path] =
    Safety
      .fromTry(Try(write))
      .left
      .map(_ => ProcessingError.audioValidation(s"IO error writing $what to temp WAV file in $workDir"))
}

object WhisperSpeechToText {

  /** Thirty minutes: a transcription that takes longer is stopped, with the CLI and the processes it started. */
  val DefaultTimeout: FiniteDuration = 30.minutes
  import SttJsonSupport._

  /** The output formats whose content is a transcript: subtitle formats carry cue numbers and times. */
  private[stt] val SupportedOutputFormats: Set[String] = Set("txt", "json")

  final private[speech] case class ParsedOutput(
    text: String,
    language: Option[String],
    confidence: Option[Double],
    timestamps: List[WordTimestamp]
  )

  private[stt] def effectiveOutputFormat(
    configuredOutputFormat: String,
    options: STTOptions
  ): String =
    // Word confidences come with the JSON output's words, so a threshold needs it too (#3146).
    if (options.enableTimestamps || options.confidenceThreshold > 0.0) "json" else configuredOutputFormat

  private[stt] def checkOutputFormat(format: String): Result[Unit] =
    if (SupportedOutputFormats.contains(format)) Right(())
    else
      Left(
        STTError.InvalidInput(
          s"Whisper output format '$format' is not supported: use ${SupportedOutputFormats.toList.sorted.mkString(" or ")}"
        )
      )

  private[stt] def buildArgs(
    command: Seq[String],
    model: String,
    configuredOutputFormat: String,
    inputPath: Path,
    outputDir: Path,
    options: STTOptions
  ): Seq[String] = {
    val effectiveFormat = effectiveOutputFormat(configuredOutputFormat, options)
    val baseArgs = command ++ Seq(
      inputPath.toString,
      "--model",
      model,
      "--output_format",
      effectiveFormat,
      "--output_dir",
      outputDir.toString,
      // openai-whisper prints progress and every segment to stdout unless told not to.
      "--verbose",
      "False"
    )

    // Flags follow the openai-whisper CLI dialect (underscored), matching the default `whisper` command:
    // --output_format / --language / --initial_prompt / --word_timestamps. openai-whisper's
    // --word_timestamps takes an explicit boolean value, hence the trailing "True". Its --language
    // accepts a primary language only, so `en-US` is passed as `en`, as the OpenAI client does.
    val optFlags = List(
      // `--flag=value`, so a prompt starting with `-` is not read as an option (#3145).
      options.language.map(l => Seq(s"--language=${CloudSpeechSupport.primaryLanguage(l)}")),
      options.prompt.map(p => Seq(s"--initial_prompt=$p")),
      if (options.enableTimestamps || options.confidenceThreshold > 0.0) Some(Seq("--word_timestamps", "True"))
      else None
    ).flatten

    baseArgs ++ optFlags.combineAll
  }

  /**
   * The transcript the program wrote into `outputDir`: `<input stem>.<format>`, which is how
   * openai-whisper names it, else the only `.<format>` file there. `outputDir` is private to one call,
   * so nothing else can have written into it.
   */
  private[stt] def readCliOutput(outputDir: Path, inputPath: Path, format: String): Option[String] = {
    val fileName = inputPath.getFileName.toString
    val stem     = if (fileName.contains(".")) fileName.substring(0, fileName.lastIndexOf('.')) else fileName
    val expected = outputDir.resolve(s"$stem.$format")
    def onlyFileOfFormat: Option[Path] =
      Try(Using.resource(Files.list(outputDir))(_.iterator().asScala.toList)).toOption
        .map(_.filter(p => Files.isRegularFile(p) && p.getFileName.toString.endsWith(s".$format")))
        .collect { case single :: Nil => single }
    Option
      .when(Files.isRegularFile(expected))(expected)
      .orElse(onlyFileOfFormat)
      .flatMap(p => Try(Files.readString(p)).toOption)
  }

  private[stt] def stderrSuffix(completed: CommandRuns.Completed): String =
    if (completed.stderrTail.trim.isEmpty) "" else s"; stderr: ${completed.stderrTail.trim}"

  private[stt] def createWorkDir(): Result[Path] =
    Safety
      .fromTry(Try(Files.createTempDirectory("llm4s-whisper-")))
      .left
      .map(_ => ProcessingError.audioValidation("IO error creating a temporary directory for Whisper"))

  /** Deletes `dir` and everything under it, best effort. */
  private[stt] def deleteRecursively(dir: Path): Unit =
    Try(Using.resource(Files.walk(dir))(_.sorted(Comparator.reverseOrder[Path]()).iterator().asScala.toList))
      .foreach(_.foreach(p => Try(Files.deleteIfExists(p))))

  private[speech] def parseOutput(
    output: String,
    options: STTOptions
  ): ParsedOutput =
    Try(ujson.read(output)).toOption match {
      case Some(json) =>
        val programText   = stringField(json, "text").map(_.trim).filter(_.nonEmpty)
        val parsedWords   = extractWords(json, programText.getOrElse(""))
        val retained      = parsedWords.filter(w => passes(w.timestamp, options.confidenceThreshold))
        val retainedWords = retained.map(_.timestamp)
        // With every word kept, the transcript is the program's own. Otherwise it is the words that passed: a threshold
        // no word passes leaves nothing, not everything (#3146).
        val text = programText.filter(_ => retained.size == parsedWords.size).getOrElse(joinWords(retained))

        ParsedOutput(
          text = text,
          language = stringField(json, "language"),
          confidence = extractConfidence(json, retainedWords),
          timestamps = retainedWords
        )
      case None => plainText(output)
    }

  private def plainText(output: String): ParsedOutput =
    ParsedOutput(text = output.trim, language = None, confidence = None, timestamps = Nil)

  /** The transcription in `output`, which the program wrote in `format`. */
  private[stt] def toTranscription(
    output: String,
    format: String,
    options: STTOptions
  ): Result[Transcription] = {
    // Text is taken as it is: a transcript such as "42" is valid JSON too
    val parsed = if (format == "json") parseOutput(output, options) else plainText(output)
    val text   = parsed.text.trim
    if (text.isEmpty) {
      Left(ProcessingError.audioValidation("Transcription produced empty text"))
    } else {
      Right(
        Transcription(
          text = text,
          language = parsed.language.orElse(options.language),
          confidence = parsed.confidence,
          timestamps = if (options.enableTimestamps) parsed.timestamps else Nil,
          meta = None
        )
      )
    }
  }

  /** A word of the output, and whether whitespace stands before it in the transcript. */
  final private case class Word(timestamp: WordTimestamp, spaced: Boolean)

  private def extractWords(json: Value, text: String): List[Word] = {
    val rootWords = arrayField(json, "words").flatMap(parseWord)
    val words =
      if (rootWords.nonEmpty) rootWords
      else arrayField(json, "segments").flatMap(segment => arrayField(segment, "words").flatMap(parseWord))
    withSpacing(words, text)
  }

  /**
   * openai-whisper writes a word with the space before it (" well", "-known"), and gives Chinese, Japanese and Thai one
   * character at a time with none, so words cannot all be joined by a space. For a word written without one, `text`
   * tells whether whitespace stands before it; one that is not in `text` is taken to be a separate word.
   */
  private def withSpacing(words: Seq[(String, WordTimestamp)], text: String): List[Word] =
    words
      .foldLeft((0, List.empty[Word])) { case ((from, done), (raw, timestamp)) =>
        val at     = text.indexOf(timestamp.word, from)
        val spaced = raw.head.isWhitespace || at < 0 || (at > 0 && text.charAt(at - 1).isWhitespace)
        (if (at < 0) from else at + timestamp.word.length, Word(timestamp, spaced) :: done)
      }
      ._2
      .reverse

  private def joinWords(words: List[Word]): String =
    words.map(w => (if (w.spaced) " " else "") + w.timestamp.word).mkString.trim

  /** The word as the program wrote it, surrounding whitespace included, and its timestamp. */
  private def parseWord(value: Value): Option[(String, WordTimestamp)] =
    for {
      raw   <- stringField(value, "word").filter(_.trim.nonEmpty)
      start <- extractTimestamp(value, List("start", "start_sec", "from"))
      end   <- extractTimestamp(value, List("end", "end_sec", "to"))
      timestamp <- WordTimestamp
        .validate(
          word = raw.trim,
          startSec = start,
          endSec = end,
          confidence = extractConfidenceValue(value)
        )
        .toOption
    } yield raw -> timestamp

  private def extractTimestamp(value: Value, keys: List[String]): Option[Double] =
    keys.iterator.map(doubleField(value, _)).collectFirst { case Some(v) => v }

  private def extractConfidenceValue(value: Value): Option[Double] =
    List("confidence", "probability", "prob", "score").iterator
      .map(doubleField(value, _))
      .collectFirst { case Some(v) => v }

  private def extractConfidence(json: Value, words: Seq[WordTimestamp]): Option[Double] = {
    val wordConfidence = averageConfidence(words)
    wordConfidence.orElse {
      val segmentConfidence = arrayField(json, "segments").flatMap { segment =>
        List("confidence", "probability", "prob", "score").iterator
          .map(doubleField(segment, _))
          .collectFirst { case Some(v) => v }
      }
      if (segmentConfidence.nonEmpty) Some(segmentConfidence.sum / segmentConfidence.size) else None
    }
  }

  private def passes(word: WordTimestamp, threshold: Double): Boolean =
    threshold <= 0.0 || word.meetsConfidence(threshold)

}
