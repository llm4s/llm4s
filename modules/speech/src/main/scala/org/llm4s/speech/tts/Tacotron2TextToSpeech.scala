package org.llm4s.speech.tts

import org.llm4s.error.{ CancelledError, ProcessingError, ValidationError }
import org.llm4s.speech.util.CommandRuns
import org.llm4s.types.Result
import org.llm4s.speech.{ AudioFormat, GeneratedAudio, OptionChecks }
import org.llm4s.speech.io.WavFileGenerator

import scala.concurrent.duration._

/**
 * Tacotron2 integration via CLI or local server. This is a thin adapter;
 * actual model hosting is assumed external.
 *
 * Each value is passed as `--flag=value`, so text starting with `-` is not read as an option, and the output path
 * is absolute (#3145). The run is bounded by `timeout`: on timeout or interrupt the CLI and every process it started
 * are killed. A non-zero exit is an error with the code and the end of the CLI's stderr, and the temporary file the
 * CLI writes the speech to is deleted on success and failure alike.
 */
final class Tacotron2TextToSpeech(
  command: Seq[String] = Seq("tacotron2-cli"),
  timeout: FiniteDuration = Tacotron2TextToSpeech.DefaultTimeout
) extends TextToSpeech {
  override val name: String = "tacotron2-cli"

  override def synthesize(text: String, options: TTSOptions): Result[GeneratedAudio] =
    for {
      _ <- Either.cond(
        options.outputFormat != AudioFormat.Mp3,
        (),
        ValidationError("outputFormat", "Tacotron2 produces PCM; MP3 output is only offered by the cloud TTS clients")
      )
      _     <- Either.cond(text.trim.nonEmpty, (), ValidationError("text", "must not be empty"))
      _     <- OptionChecks.ttsValues(options)
      audio <- WavFileGenerator.managedTempWavFile("llm4s-tts-").use(tmpOut => run(text, options, tmpOut))
    } yield audio.copy(format = options.outputFormat)

  private def run(text: String, options: TTSOptions, tmpOut: java.nio.file.Path): Result[GeneratedAudio] = {
    val optFlags = List(
      options.voice.map(v => s"--voice=$v"),
      options.language.map(l => s"--lang=$l"),
      options.speakingRate.map(r => s"--rate=$r"),
      options.pitchSemitones.map(p => s"--pitch=$p"),
      options.volumeGainDb.map(v => s"--gain=$v")
    ).flatten
    val args = command ++ Seq(s"--text=$text", s"--out=${tmpOut.toAbsolutePath}") ++ optFlags
    for {
      completed <- CommandRuns
        .run(args, timeout)
        .left
        .map {
          // An interrupt stops the program and is a cancellation, not a failed run (design section 4.4).
          case interrupted: InterruptedException => CancelledError("tacotron2.synthesize", Some(interrupted))
          case t: CommandRuns.TimedOut =>
            ProcessingError.audioValidation(s"Tacotron2 CLI did not finish within ${t.timeout} and was stopped")
          case e => ProcessingError.audioValidation(s"Tacotron2 CLI could not be run: ${e.getClass.getSimpleName}")
        }
      _ <-
        if (completed.exitCode == 0) Right(())
        else
          Left(
            ProcessingError.audioValidation(
              s"Tacotron2 CLI exited with code ${completed.exitCode}" +
                (if (completed.stderrTail.trim.isEmpty) "" else s"; stderr: ${completed.stderrTail.trim}")
            )
          )
      audio <- WavFileGenerator.readWavFile(tmpOut)
    } yield audio
  }
}

object Tacotron2TextToSpeech {

  /** Ten minutes: a synthesis that takes longer is stopped. */
  val DefaultTimeout: FiniteDuration = 10.minutes
}
