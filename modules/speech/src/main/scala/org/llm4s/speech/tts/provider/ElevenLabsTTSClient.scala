package org.llm4s.speech.tts.provider

import org.llm4s.http.Llm4sHttpClient
import org.llm4s.speech.{ AudioFormat, AudioMeta, CloudSpeechSupport, GeneratedAudio, OptionChecks }
import org.llm4s.speech.config.TTSConfig
import org.llm4s.speech.tts.{ TTSError, TTSOptions, TextToSpeech }
import org.llm4s.types.Result

import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import scala.concurrent.duration._

/**
 * ElevenLabs text-to-speech (`POST /v1/text-to-speech/{voice_id}`).
 *
 * Requests `output_format=pcm_24000` (raw 24 kHz, 16-bit, mono little-endian samples), so
 * [[org.llm4s.speech.GeneratedAudio.data GeneratedAudio.data]] is headerless PCM described by an honest [[org.llm4s.speech.AudioMeta AudioMeta]]. Write it out with
 * [[org.llm4s.speech.io.WavFileGenerator.saveAsWav]]. With `options.outputFormat = AudioFormat.Mp3` it requests
 * `mp3_44100_128` and returns the MP3 bytes untouched. `options.voice` overrides the configured voice id.
 *
 * @param config     configuration from [[org.llm4s.speech.config.SpeechConfigLoader.tts]]; `model` is the
 *                   ElevenLabs `model_id` and `voice` the voice id
 * @param httpClient HTTP transport, replaceable in tests
 */
final class ElevenLabsTTSClient(config: TTSConfig, httpClient: Llm4sHttpClient = Llm4sHttpClient.create())
    extends TextToSpeech {

  override val name: String = "elevenlabs-tts"

  override def synthesize(text: String, options: TTSOptions): Result[GeneratedAudio] =
    for {
      apiKey <- config.currentApiKey()
      // `speed` and `language_code` are sent; there is no pitch or volume (#3146).
      _     <- OptionChecks.tts(options, name, language = true, speakingRate = true, pitch = false, volume = false)
      _     <- ElevenLabsTTSClient.requireSpeed(options.speakingRate)
      input <- CloudSpeechSupport.requireText(text)
      voiceId = URLEncoder.encode(options.voice.getOrElse(config.voice), StandardCharsets.UTF_8).replace("+", "%20")
      response <- httpClient.postRaw(
        s"${config.baseUrl}/v1/text-to-speech/$voiceId?output_format=${ElevenLabsTTSClient.outputFormat(options.outputFormat)}",
        Map("xi-api-key" -> apiKey.reveal, "Content-Type" -> "application/json"),
        ujson.write(ElevenLabsTTSClient.body(input, config.model, options)),
        60.seconds
      )
      audio <- CloudSpeechSupport.rawBody(name, response, apiKey)
      _     <- Either.cond(audio.nonEmpty, (), TTSError.SynthesisFailed("ElevenLabs returned an empty audio body"))
    } yield GeneratedAudio(audio, ElevenLabsTTSClient.metaFor(options.outputFormat), options.outputFormat)
}

object ElevenLabsTTSClient {

  /** ElevenLabs documents `voice_settings.speed` from 0.7 to 1.2. */
  private[tts] val MinSpeed: Double = 0.7
  private[tts] val MaxSpeed: Double = 1.2

  private[tts] def requireSpeed(rate: Option[Double]): Result[Unit] =
    rate match {
      case Some(r) if !(r >= MinSpeed && r <= MaxSpeed) =>
        Left(
          org.llm4s.error.ValidationError(
            "speakingRate",
            s"must be between $MinSpeed and $MaxSpeed for ElevenLabs, got $r"
          )
        )
      case _ => Right(())
    }

  /** The request body: the text, the model and, when set, `voice_settings.speed` and `language_code`. */
  private[tts] def body(text: String, model: String, options: TTSOptions): ujson.Obj = {
    val json = ujson.Obj("text" -> text, "model_id" -> model)
    options.speakingRate.foreach(rate => json("voice_settings") = ujson.Obj("speed" -> rate))
    options.language.foreach(l => json("language_code") = CloudSpeechSupport.primaryLanguage(l))
    json
  }

  /** ElevenLabs' `pcm_24000` output: 24 kHz, 16-bit, mono. */
  val PcmMeta: AudioMeta = AudioMeta(sampleRate = 24000, numChannels = 1, bitDepth = 16)

  /**
   * ElevenLabs' `mp3_44100_128` output (opt-in); the bytes are returned untouched. The 44.1 kHz mono labels are
   * nominal: the sample rate is the one in the format name, the channel count is assumed, and neither is verified
   * against the service; `bitDepth = 0` because MP3 has no sample width.
   */
  val Mp3Meta: AudioMeta = AudioMeta(sampleRate = 44100, numChannels = 1, bitDepth = 0)

  private[tts] val OutputFormat    = "pcm_24000"
  private[tts] val Mp3OutputFormat = "mp3_44100_128"

  private[tts] def outputFormat(format: AudioFormat): String =
    if (format == AudioFormat.Mp3) Mp3OutputFormat else OutputFormat

  private[tts] def metaFor(format: AudioFormat): AudioMeta =
    if (format == AudioFormat.Mp3) Mp3Meta else PcmMeta
}
