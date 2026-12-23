package org.llm4s.speech.stt.provider

import org.llm4s.error.ValidationError
import org.llm4s.http.{ Llm4sHttpClient, MultipartPart }
import org.llm4s.speech.{ AudioInput, CloudSpeechSupport, OptionChecks }
import org.llm4s.speech.config.STTConfig
import org.llm4s.speech.io.{ AudioDecoding, WavFileGenerator }
import org.llm4s.speech.stt.{ STTError, STTOptions, SpeechToText, Transcription, WordTimestamp }
import org.llm4s.syntax.toResult
import org.llm4s.types.Result

import java.nio.file.{ Files, Path }
import scala.concurrent.duration._
import scala.util.Try

/**
 * OpenAI speech-to-text (`POST /v1/audio/transcriptions`, the Whisper API).
 *
 * `FileAudio` is uploaded as it is; `BytesAudio` and `StreamAudio` are WAV data, as for the other
 * STT engines, and are staged in a temporary file that is deleted afterwards.
 *
 * `options.language` is sent as the ISO 639-1 prefix of the tag (`en-US` becomes `en`),
 * `options.prompt` as `prompt`, and `options.enableTimestamps` switches the request to
 * `verbose_json` with word granularity.
 *
 * @param config     configuration from [[org.llm4s.speech.config.SpeechConfigLoader.stt]]
 * @param httpClient HTTP transport, replaceable in tests
 */
final class OpenAISTTClient(config: STTConfig, httpClient: Llm4sHttpClient = Llm4sHttpClient.create())
    extends SpeechToText {

  override val name: String = "openai-stt"

  override val supportedFormats: List[String] =
    List("audio/wav", "audio/mpeg", "audio/mp4", "audio/m4a", "audio/ogg", "audio/webm", "audio/flac")

  override def transcribe(input: AudioInput, options: STTOptions): Result[Transcription] =
    // OpenAI returns no confidence, so a threshold could not be applied (#3146).
    OptionChecks
      .stt(options, name, timestamps = true, prompt = true, confidence = false)
      .flatMap(_ => OpenAISTTClient.requireTimestampModel(config.model, options))
      .flatMap(_ => transcribeChecked(input, options))

  private def transcribeChecked(input: AudioInput, options: STTOptions): Result[Transcription] =
    input match {
      case AudioInput.FileAudio(path) =>
        if (!Files.isRegularFile(path)) Left(ValidationError("audio", s"$path is not a readable file"))
        else
          Try(Files.size(path)).toResult.flatMap(OpenAISTTClient.requireUploadSize).flatMap(_ => upload(path, options))
      case other =>
        // Raw PCM (what the TTS clients return) gets a WAV header; a WAV is rewritten as one (#3143).
        AudioDecoding
          .uploadBytes(other, OpenAISTTClient.MaxUploadBytes)
          .flatMap(b => OpenAISTTClient.requireUploadSize(b.length.toLong).map(_ => b))
          .flatMap { bytes =>
            WavFileGenerator.managedTempWavFile("llm4s-openai-stt-").use { tmp =>
              Try(Files.write(tmp, bytes)).toResult.flatMap(_ => upload(tmp, options))
            }
          }
    }

  private def upload(path: Path, options: STTOptions): Result[Transcription] = {
    val fields: Seq[MultipartPart] =
      Seq(
        MultipartPart.FilePart("file", path, path.getFileName.toString),
        MultipartPart.TextField("model", config.model)
      ) ++
        options.language.map(l => MultipartPart.TextField("language", CloudSpeechSupport.primaryLanguage(l))) ++
        options.prompt.map(p => MultipartPart.TextField("prompt", p)) ++
        (if (options.enableTimestamps)
           Seq(
             MultipartPart.TextField("response_format", "verbose_json"),
             MultipartPart.TextField("timestamp_granularities[]", "word")
           )
         else Seq.empty)

    for {
      apiKey <- config.currentApiKey()
      _      <- CloudSpeechSupport.requireApiKey("OpenAI STT", apiKey)
      response <- httpClient.postMultipart(
        s"${config.baseUrl}/v1/audio/transcriptions",
        Map("Authorization" -> s"Bearer ${apiKey.reveal}"),
        fields,
        120.seconds
      )
      body          <- CloudSpeechSupport.textBody(name, response, apiKey)
      transcription <- OpenAISTTClient.parse(body, options)
    } yield transcription
  }
}

object OpenAISTTClient {

  /** OpenAI's documented upload limit for `/v1/audio/transcriptions`: 25 MB. */
  private[provider] val MaxUploadBytes: Long = 25L * 1024 * 1024

  /** The upload when it is within [[MaxUploadBytes]], else a `ValidationError` before anything is sent (#3143). */
  private[provider] def requireUploadSize(bytes: Long): Result[Unit] =
    if (bytes <= MaxUploadBytes) Right(())
    else
      Left(
        ValidationError(
          "audio",
          s"is $bytes bytes, over OpenAI's ${MaxUploadBytes / (1024 * 1024)} MB transcription upload limit; split it"
        )
      )

  /** OpenAI: "the `timestamp_granularities[]` parameter is only supported for `whisper-1`". */
  private[provider] val TimestampModel = "whisper-1"

  private[provider] def requireTimestampModel(model: String, options: STTOptions): Result[Unit] =
    if (options.enableTimestamps && model != TimestampModel)
      Left(
        ValidationError(
          "enableTimestamps",
          s"word timestamps are only supported by OpenAI's $TimestampModel model, not '$model'"
        )
      )
    else Right(())

  private[provider] def parse(body: String, options: STTOptions): Result[Transcription] =
    Try {
      val json = ujson.read(body)
      val text = json("text").str.trim
      val words = json.obj
        .get("words")
        .map(_.arr.toList.flatMap { w =>
          for {
            word  <- w.obj.get("word").flatMap(_.strOpt).map(_.trim).filter(_.nonEmpty)
            start <- w.obj.get("start").flatMap(_.numOpt)
            end   <- w.obj.get("end").flatMap(_.numOpt)
            if start >= 0 && end >= start
          } yield WordTimestamp(word, start, end)
        })
        .getOrElse(Nil)
      (text, words, json.obj.get("language").flatMap(_.strOpt))
    }.toResult.left
      .map(e => STTError.ProcessingFailed(s"Failed to parse OpenAI STT response: ${e.message}"))
      .flatMap { case (text, words, detected) =>
        if (text.isEmpty) Left(STTError.ProcessingFailed("OpenAI STT returned an empty transcription"))
        else Right(Transcription(text, options.language.orElse(detected), timestamps = words))
      }
}
