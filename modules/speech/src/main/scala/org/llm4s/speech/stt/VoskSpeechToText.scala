package org.llm4s.speech.stt

import org.llm4s.speech.{ AudioInput, OptionChecks }
import org.llm4s.types.Result
import org.llm4s.error.ProcessingError
import org.vosk.Model
import org.vosk.Recognizer
import java.io.ByteArrayInputStream
import scala.util.{ Try, Using }
import java.nio.file.{ Files, Paths }
import org.llm4s.error.Safety
import org.llm4s.speech.io.AudioDecoding
import org.llm4s.speech.processing.AudioPreprocessing
import org.slf4j.LoggerFactory
import ujson.Value

/**
 * Vosk-based speech-to-text implementation.
 * Replaces Sphinx4 as it's more actively maintained and has better performance.
 *
 * @param modelPath Path to the Vosk model directory. Defaults to standard Vosk model location.
 * @param targetSampleRate Target sample rate for audio preprocessing (Hz). Vosk standard is 16000.
 * @param bufferSize Buffer size for audio processing (bytes). Larger sizes may improve throughput.
 */
final class VoskSpeechToText(
  modelPath: Option[String] = None,
  targetSampleRate: Int = VoskSpeechToText.DEFAULT_SAMPLE_RATE,
  bufferSize: Int = VoskSpeechToText.DEFAULT_BUFFER_SIZE
) extends SpeechToText {

  private val logger = LoggerFactory.getLogger(getClass)

  override val name: String = "vosk"

  override val supportedFormats: List[String] = List("audio/wav", "audio/pcm")

  /** Whether the model directory exists, so a model can be loaded (#3145). */
  override def isAvailable: Result[Boolean] =
    Right(
      modelRef.isDefined || Try(Files.isDirectory(Paths.get(modelPath.getOrElse(VoskSpeechToText.DEFAULT_MODEL_PATH))))
        .getOrElse(false)
    )

  /**
   * Lazily-loaded Vosk model, cached to avoid reloading on each transcribe() (models are large).
   * Reads outside the lock are safe via the @volatile read; writes occur only under synchronized.
   */
  @volatile private var modelRef: Option[Model] = None

  private def getOrLoadModel(): Result[Model] = modelRef match {
    case Some(m) => Right(m)
    case None =>
      synchronized {
        modelRef match {
          case Some(m) => Right(m)
          case None =>
            val path = modelPath.getOrElse(VoskSpeechToText.DEFAULT_MODEL_PATH)
            logger.info("Loading Vosk model from {}", path)
            Try(new Model(path)).fold(
              e => {
                logger.error(s"Failed to load Vosk model from $path", e)
                Left(STTError.EngineNotAvailable(s"Failed to load the Vosk model from $path: ${e.getMessage}"))
              },
              m => {
                modelRef = Some(m)
                Right(m)
              }
            )
        }
      }
  }

  /**
   * Close the cached Vosk model and release resources.
   * Safe to call multiple times (idempotent).
   * Should be called when the instance is no longer needed, especially in long-lived processes.
   */
  def close(): Unit = synchronized {
    modelRef.foreach { m =>
      logger.info("Closing Vosk model")
      Try(m.close()).failed.foreach(e => logger.warn("Error closing Vosk model", e))
    }
    modelRef = None
  }

  override def transcribe(input: AudioInput, options: STTOptions): Result[Transcription] = {
    val startTime = System.nanoTime()
    for {
      // The model decides the language, so `language` is accepted and not reported; there is no prompt (#3146).
      _          <- OptionChecks.stt(options, name, timestamps = true, prompt = false, confidence = true)
      audioBytes <- prepareAudioForVosk(input)
      model      <- getOrLoadModel()
      transcription <- Safety
        .fromTry(Try(Using.resource(new ByteArrayInputStream(audioBytes)) { audio =>
          Using.resource(new Recognizer(model, targetSampleRate.toFloat)) { recognizer =>
            transcribeAudio(audio, recognizer, bufferSize, options)
          }
        }))
        .left
        .map { case e: Throwable =>
          logger.error("Vosk transcription failed", e)
          ProcessingError.audioValidation("Vosk transcription failed", Some(e))
        }
    } yield {
      val processingTime = scala.concurrent.duration.Duration.fromNanos(System.nanoTime() - startTime)
      transcription.copy(processingTime = Some(processingTime))
    }
  }

  /**
   * Transcribe audio stream using Vosk recognizer.
   *
   * @param audio Input audio stream (ByteArrayInputStream)
   * @param recognizer Configured Vosk recognizer
   * @param bufferSize Size of read buffer per iteration
   * @param options STT options (language, timestamps, etc.)
   * @return Transcription result
   */
  private def transcribeAudio(
    audio: ByteArrayInputStream,
    recognizer: Recognizer,
    bufferSize: Int,
    options: STTOptions
  ): Transcription = {
    recognizer.setWords(VoskSpeechToText.shouldRequestWordMetadata(options))

    val buffer   = new Array[Byte](bufferSize)
    val segments = List.newBuilder[VoskSpeechToText.ParsedSegment]

    var bytesRead = audio.read(buffer)

    while (bytesRead > 0) {
      if (recognizer.acceptWaveForm(buffer, bytesRead)) {
        segments += VoskSpeechToText.parseSegment(recognizer.getResult)
      }
      bytesRead = audio.read(buffer)
    }

    segments += VoskSpeechToText.parseSegment(recognizer.getFinalResult)

    VoskSpeechToText.buildTranscription(segments.result(), options)
  }

  /**
   * Prepare audio input by converting to raw bytes and standardizing format.
   *
   * @param input Audio input (file, bytes, or stream)
   * @return Result containing raw audio bytes or ProcessingError
   */
  private def prepareAudioForVosk(input: AudioInput): Result[Array[Byte]] =
    VoskSpeechToText.prepare(input, targetSampleRate)

}

object VoskSpeechToText {

  /**
   * `input` as the recognizer takes it: 16-bit mono PCM at `targetSampleRate`. Silence is kept, so word times are
   * relative to the start of the input.
   */
  private[speech] def prepare(input: AudioInput, targetSampleRate: Int): Result[Array[Byte]] =
    // One decoder for every input (#3143): a WAV file's header is parsed, never fed to the recognizer as audio, and
    // the result is mixed down and resampled to the rate the recognizer is set to, files included. Silence is not
    // trimmed: the recognizer's word times must stay relative to the start of the input.
    for {
      pcm       <- AudioDecoding.decode(input)
      mono      <- AudioPreprocessing.toMono(pcm.data, pcm.meta)
      resampled <- AudioPreprocessing.resamplePcm16(mono._1, mono._2, targetSampleRate)
    } yield resampled._1
  import SttJsonSupport.{ stringField, doubleField, arrayField }

  /** Default Vosk model path for small English model */
  val DEFAULT_MODEL_PATH: String = "models/vosk-model-small-en-us-0.15"

  /** Standard sample rate expected by Vosk (Hz) */
  val DEFAULT_SAMPLE_RATE: Int = 16000

  /** Default buffer size for audio processing (bytes) */
  val DEFAULT_BUFFER_SIZE: Int = 4096

  final private[speech] case class ParsedSegment(
    text: String,
    words: List[WordTimestamp]
  )

  private[stt] def shouldRequestWordMetadata(options: STTOptions): Boolean =
    options.enableTimestamps || options.confidenceThreshold > 0.0

  private[speech] def parseSegment(json: String): ParsedSegment =
    Try(ujson.read(json)).toOption match {
      case Some(value) =>
        ParsedSegment(
          text = stringField(value, "text").getOrElse("").trim,
          words = arrayField(value, "result").flatMap(parseWord).toList
        )
      case None => ParsedSegment("", Nil)
    }

  private[stt] def applyConfidenceThreshold(
    words: Seq[WordTimestamp],
    threshold: Double
  ): Seq[WordTimestamp] =
    if (threshold <= 0.0) words else words.filter(_.meetsConfidence(threshold))

  private[stt] def renderWords(words: Seq[WordTimestamp]): String =
    SttJsonSupport.renderWords(words)

  private[stt] def averageConfidence(words: Seq[WordTimestamp]): Option[Double] =
    SttJsonSupport.averageConfidence(words)

  private[speech] def buildTranscription(
    parsedSegments: Seq[ParsedSegment],
    options: STTOptions
  ): Transcription = {
    val parsedWords   = parsedSegments.flatMap(_.words)
    val filteredWords = applyConfidenceThreshold(parsedWords, options.confidenceThreshold)
    // A threshold no word passes leaves nothing, not everything (#3146).
    val filtering         = options.confidenceThreshold > 0.0 && parsedWords.nonEmpty
    val retainedWords     = filteredWords
    val filteredText      = renderWords(filteredWords)
    val unfilteredText    = parsedSegments.map(_.text).mkString(" ").trim
    val finalText         = if (filtering || filteredText.nonEmpty) filteredText else unfilteredText
    val overallConfidence = averageConfidence(retainedWords)

    Transcription(
      text = finalText,
      // The model decides the language; `options.language` is not used, so it is not reported (#3146).
      language = None,
      confidence = overallConfidence,
      timestamps = if (options.enableTimestamps) retainedWords.toList else Nil,
      meta = None
    )
  }

  private def parseWord(value: Value): Option[WordTimestamp] =
    for {
      word  <- stringField(value, "word").map(_.trim).filter(_.nonEmpty)
      start <- doubleField(value, "start")
      end   <- doubleField(value, "end")
      timestamp <- WordTimestamp
        .validate(
          word = word,
          startSec = start,
          endSec = end,
          confidence = doubleField(value, "conf").orElse(doubleField(value, "confidence"))
        )
        .toOption
    } yield timestamp
}
