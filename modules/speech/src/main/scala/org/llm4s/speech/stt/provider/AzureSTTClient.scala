package org.llm4s.speech.stt.provider

import org.llm4s.http.Llm4sHttpClient
import org.llm4s.speech.{ AudioInput, CloudSpeechSupport, OptionChecks }
import org.llm4s.speech.config.STTConfig
import org.llm4s.speech.io.AudioDecoding
import org.llm4s.speech.processing.AudioPreprocessing
import org.llm4s.speech.stt.{ STTError, STTOptions, SpeechToText, Transcription }
import org.llm4s.syntax.toResult
import org.llm4s.types.Result

import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import scala.concurrent.duration._
import scala.util.Try

/**
 * Azure AI Speech speech-to-text (short-audio REST API, `POST /speech/recognition/conversation/cognitiveservices/v1`).
 *
 * The REST endpoint recognises at most about 60 seconds of audio and takes WAV (PCM) input:
 * `FileAudio`, `BytesAudio` and `StreamAudio` are all read as WAV data, and the sample rate is
 * read from the WAV header, falling back to the input's `sampleRate`, then 16 kHz.
 *
 * The recognition language is `options.language`, else the configured default (`model` of the
 * config, e.g. `azure/en-US`).
 *
 * @param config     configuration from [[org.llm4s.speech.config.SpeechConfigLoader.stt]]; `baseUrl` is the
 *                   regional `https://<region>.stt.speech.microsoft.com` endpoint
 * @param httpClient HTTP transport, replaceable in tests
 */
final class AzureSTTClient(config: STTConfig, httpClient: Llm4sHttpClient = Llm4sHttpClient.create())
    extends SpeechToText {

  override val name: String = "azure-stt"

  override val supportedFormats: List[String] = List("audio/wav")

  override def transcribe(input: AudioInput, options: STTOptions): Result[Transcription] =
    for {
      apiKey <- config.currentApiKey()
      // The simple-format short-audio endpoint returns no timestamps or confidence and takes no prompt (#3146).
      _     <- OptionChecks.stt(options, name, timestamps = false, prompt = false, confidence = false)
      audio <- AzureSTTClient.prepare(input)
      sampleRate = AzureSTTClient.DefaultSampleRate
      language   = options.language.getOrElse(config.model)
      response <- httpClient.postBytes(
        s"${config.baseUrl}/speech/recognition/conversation/cognitiveservices/v1" +
          s"?language=${URLEncoder.encode(language, StandardCharsets.UTF_8)}&format=simple",
        Map(
          "Ocp-Apim-Subscription-Key" -> apiKey.reveal,
          "Content-Type"              -> s"audio/wav; codecs=audio/pcm; samplerate=$sampleRate",
          "Accept"                    -> "application/json"
        ),
        audio,
        120.seconds
      )
      body          <- CloudSpeechSupport.textBody(name, response, apiKey)
      transcription <- AzureSTTClient.parse(body, language)
    } yield transcription
}

object AzureSTTClient {

  private[provider] val DefaultSampleRate = 16000

  /** Azure's REST endpoint for short audio recognises at most about 60 seconds per request. */
  private[provider] val MaxSeconds = 60.0

  /**
   * `input` as the endpoint documents its input: 16 kHz mono 16-bit PCM in a WAV container (#3143). Any WAV, or raw
   * PCM at its declared rate, is decoded, mixed down and resampled; a file that is not WAV (MP3, say) is an
   * `UnsupportedFormat`, and audio over [[MaxSeconds]] a `ValidationError`, before anything is sent.
   */
  private[speech] def prepare(input: AudioInput): Result[Array[Byte]] =
    for {
      pcm <- AudioDecoding.decode(input)
      _ <-
        if (pcm.durationSeconds <= MaxSeconds) Right(())
        else
          Left(
            org.llm4s.error.ValidationError(
              "audio",
              "is %.1f s long; Azure's short-audio endpoint takes at most %.0f s"
                .formatLocal(java.util.Locale.ROOT, pcm.durationSeconds, MaxSeconds)
            )
          )
      // Mixed down and resampled only: silence is kept, so the recording is sent as it was.
      mono      <- AudioPreprocessing.toMono(pcm.data, pcm.meta)
      resampled <- AudioPreprocessing.resamplePcm16(mono._1, mono._2, DefaultSampleRate)
      wav       <- AudioDecoding.toWav(AudioDecoding.Pcm(resampled._1, resampled._2))
    } yield wav

  private[provider] def parse(body: String, language: String): Result[Transcription] =
    Try {
      val json = ujson.read(body)
      (
        json.obj.get("RecognitionStatus").flatMap(_.strOpt).getOrElse("Unknown"),
        json.obj.get("DisplayText").flatMap(_.strOpt).map(_.trim).getOrElse("")
      )
    }.toResult.left
      .map(e => STTError.ProcessingFailed(s"Failed to parse Azure STT response: ${e.message}"))
      .flatMap {
        case ("Success", text) if text.nonEmpty => Right(Transcription(text, Some(language)))
        case ("Success", _) => Left(STTError.ProcessingFailed("Azure STT returned an empty transcription"))
        case ("NoMatch", _) =>
          Left(STTError.ProcessingFailed("Azure STT: no speech could be recognized in the audio"))
        case ("InitialSilenceTimeout", _) =>
          Left(STTError.ProcessingFailed("Azure STT: the audio starts with silence that exceeded the timeout"))
        case (other, _) => Left(STTError.ProcessingFailed(s"Azure STT recognition failed with status: $other"))
      }
}
