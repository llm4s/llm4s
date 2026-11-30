package org.llm4s.samples.speech

import org.llm4s.error.{ LLMError, ProcessingError }
import org.llm4s.speech.AudioMeta
import org.llm4s.speech.io.WavFileGenerator
import org.llm4s.speech.processing.{ AudioConverter, AudioValidator }
import org.llm4s.syntax.toResult
import org.llm4s.types.Result
import org.slf4j.LoggerFactory

import java.nio.file.{ Files, Path }
import scala.util.Try

/**
 * `llm4s-speech`'s offline audio toolkit, with no model, no API key and no audio command installed: the input is a
 * tone the sample computes, so the output is the same on every run.
 *
 *  1. '''Input''': one second of a 440 Hz sine tone with half a second of silence before and after it, as 16-bit PCM,
 *     stereo at 44.1 kHz: plain arithmetic on a `Short` array, written little-endian into bytes.
 *  1. '''Validation''', before anything else runs: `AudioValidator.sttValidator` checks the bytes (not empty, a
 *     whole number of frames) and `STTMetadataValidator` the format (16-bit, a sample rate from 1 Hz to 48 kHz, at
 *     least one channel). Each result is printed.
 *  1. '''Preprocessing''': `AudioConverter.sttPreprocessor(16000)` downmixes to mono, resamples to 16 kHz and trims the
 *     silence at both ends (the frames quieter than amplitude 512): what a speech-to-text engine wants. The format
 *     check runs again on the result, and prints the format it passed.
 *  1. '''A failure as a value''': the same pipeline with a `filter` that wants at least two seconds of audio. The
 *     trimmed tone is one second long, so `convert` returns a `Left`; nothing is thrown.
 *  1. '''WAV round trip''': `WavFileGenerator.saveRawPcmAsWav` writes the processed audio to a file,
 *     `WavFileGenerator.readWavFile` reads it back, and the file is deleted.
 *
 * {{{
 * sbt "samples/runMain org.llm4s.samples.speech.AudioPipelineExample"
 * }}}
 */
object AudioPipelineExample {

  private val logger = LoggerFactory.getLogger(getClass)

  /** The input's format: CD audio, stereo at 44.1 kHz. */
  private[samples] val InputMeta = AudioMeta(sampleRate = 44100, numChannels = 2, bitDepth = 16)

  /** The rate the pipeline resamples to, the usual one for speech-to-text. */
  private[samples] val TargetRate = 16000

  private[samples] val ToneHz          = 440.0
  private[samples] val ToneSeconds     = 1.0
  private[samples] val SilenceSeconds  = 0.5
  private[samples] val MinimumDuration = 2.0

  /** The WAV file's name in the work directory. */
  private[samples] val WavFileName = "processed.wav"

  type Pcm = (Array[Byte], AudioMeta)

  /**
   * What each step produced.
   *
   * @param input          the generated tone, with its silence
   * @param dataCheck      `sttValidator` on the input's bytes
   * @param formatCheck    `STTMetadataValidator` on the input's format
   * @param processed      the input after `sttPreprocessor(TargetRate)`
   * @param processedCheck `STTMetadataValidator` on the processed audio's format
   * @param tooShort       the error the pipeline with the minimum-duration filter returned
   * @param readBack       the processed audio as read back from the WAV file
   * @param wavFile        where the WAV file was written; deleted once it has been read back
   */
  final case class Report(
    input: Pcm,
    dataCheck: Result[Pcm],
    formatCheck: Result[AudioMeta],
    processed: Pcm,
    processedCheck: Result[AudioMeta],
    tooShort: LLMError,
    readBack: Pcm,
    wavFile: Path
  )

  def main(args: Array[String]): Unit = {
    val outcome = Try(Files.createTempDirectory("llm4s-audio-sample")).toResult.flatMap { workDir =>
      val report = run(workDir)
      // Removed whether or not a step failed: the WAV file, if a later step stopped `run` before deleting it, then the
      // directory.
      Try(Files.deleteIfExists(workDir.resolve(WavFileName))).toResult
        .flatMap(_ => Try(Files.deleteIfExists(workDir)).toResult)
        .flatMap(_ => report)
    }

    outcome.fold(
      error => logger.error("[AudioPipelineExample] Failed: {}", error.formatted),
      report => render(report).foreach(line => logger.info(line))
    )
  }

  /** Runs every step on the generated tone, writing the WAV file into `workDir`. */
  private[samples] def run(workDir: Path): Result[Report] = {
    val input        = toneWithSilence()
    val preprocessor = AudioConverter.sttPreprocessor(TargetRate)
    val wavFile      = workDir.resolve(WavFileName)
    val dataCheck    = checkData(input)
    val formatCheck  = checkFormat(input._2)

    for {
      // The checks gate the pipeline: nothing below runs on audio either of them rejects.
      _         <- dataCheck
      _         <- formatCheck
      processed <- preprocessor.convert(input)
      // Here the error is the result this step wants: audio that passed the filter would be the failure.
      tooShort <- preprocessor
        .filter(audio => seconds(audio) >= MinimumDuration, s"Need at least $MinimumDuration s of audio")
        .convert(input)
        .fold(error => Right(error), audio => Left(unexpected(audio)))
      _        <- WavFileGenerator.saveRawPcmAsWav(processed._1, processed._2, wavFile)
      readBack <- WavFileGenerator.readWavFile(wavFile)
      _        <- Try(Files.delete(wavFile)).toResult
    } yield Report(
      input = input,
      dataCheck = dataCheck,
      formatCheck = formatCheck,
      processed = processed,
      processedCheck = checkFormat(processed._2),
      tooShort = tooShort,
      readBack = (readBack.data, readBack.meta),
      wavFile = wavFile
    )
  }

  /**
   * `SilenceSeconds` of silence, `ToneSeconds` of a `ToneHz` sine at half of full scale, then `SilenceSeconds` of
   * silence again, in `InputMeta`'s format: each frame is the same sample for the left and right channel.
   */
  private[samples] def toneWithSilence(): Pcm = {
    val rate     = InputMeta.sampleRate
    val silence  = (SilenceSeconds * rate).toInt
    val tone     = (ToneSeconds * rate).toInt
    val channels = InputMeta.numChannels
    val samples: Array[Short] = Array.tabulate((silence + tone + silence) * channels) { i =>
      val frame = i / channels - silence
      if (frame < 0 || frame >= tone) 0.toShort
      else (math.sin(2 * math.Pi * ToneHz * frame / rate) * Short.MaxValue / 2).round.toShort
    }
    val bytes = new Array[Byte](samples.length * 2)
    samples.indices.foreach { i =>
      bytes(2 * i) = (samples(i) & 0xff).toByte // little-endian: low byte first
      bytes(2 * i + 1) = ((samples(i) >> 8) & 0xff).toByte
    }
    (bytes, InputMeta)
  }

  /** `sttValidator`: the bytes are not empty and hold a whole number of frames. */
  private[samples] def checkData(audio: Pcm): Result[Pcm] = AudioValidator.sttValidator.validate(audio)

  /** `STTMetadataValidator`: 16-bit, a sample rate from 1 Hz to 48 kHz, at least one channel. */
  private[samples] def checkFormat(meta: AudioMeta): Result[AudioMeta] =
    AudioValidator.STTMetadataValidator().validate(meta)

  /** How long `audio` plays, in seconds. */
  private[samples] def seconds(audio: Pcm): Double = {
    val (bytes, meta) = audio
    bytes.length.toDouble / (meta.sampleRate * meta.numChannels * meta.bitDepth / 8)
  }

  private def unexpected(audio: Pcm): LLMError =
    ProcessingError("filter", f"expected a Left, got ${seconds(audio)}%.3f s of audio")

  private def describe(audio: Pcm): String = {
    val (bytes, meta) = audio
    f"${meta.sampleRate} Hz, ${meta.numChannels} channel(s), ${meta.bitDepth}-bit: ${bytes.length} bytes, " +
      f"${seconds(audio)}%.3f s"
  }

  private def describeCheck[A](check: Result[A])(passed: A => String): String =
    check.fold(error => s"rejected: ${error.formatted}", value => s"passed (${passed(value)})")

  private def format(meta: AudioMeta): String =
    s"${meta.sampleRate} Hz, ${meta.numChannels} channel(s), ${meta.bitDepth}-bit"

  /** The lines `main` prints. */
  private[samples] def render(report: Report): List[String] = List(
    "=== Offline audio pipeline: no model, no API key ===",
    s"1. Input:        ${describe(report.input)}",
    f"                 ($ToneSeconds%.1f s of a $ToneHz%.0f Hz tone, $SilenceSeconds%.1f s of silence each side)",
    s"2. sttValidator (bytes):          ${describeCheck(report.dataCheck)(audio => s"${audio._1.length} bytes")}",
    s"   STTMetadataValidator (format): ${describeCheck(report.formatCheck)(format)}",
    s"3. sttPreprocessor($TargetRate): ${describe(report.processed)}",
    s"   STTMetadataValidator again:    ${describeCheck(report.processedCheck)(format)}",
    f"4. A filter wanting $MinimumDuration%.1f s returns a Left: ${report.tooShort.formatted}",
    s"5. WAV round trip: wrote and read back ${describe(report.readBack)}; the file is deleted"
  )
}
