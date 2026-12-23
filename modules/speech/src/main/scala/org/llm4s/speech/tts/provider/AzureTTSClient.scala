package org.llm4s.speech.tts.provider

import org.llm4s.error.ValidationError
import org.llm4s.http.Llm4sHttpClient
import org.llm4s.speech.{ AudioFormat, AudioMeta, CloudSpeechSupport, GeneratedAudio, OptionChecks }
import org.llm4s.speech.config.TTSConfig
import org.llm4s.speech.tts.{ TTSError, TTSOptions, TextToSpeech }
import org.llm4s.types.Result

import scala.concurrent.duration._

/**
 * Azure AI Speech text-to-speech (REST `POST /cognitiveservices/v1`, SSML body).
 *
 * Requests the `raw-24khz-16bit-mono-pcm` output format, so [[org.llm4s.speech.GeneratedAudio.data GeneratedAudio.data]] is headerless
 * 24 kHz, 16-bit, mono PCM described by an honest [[org.llm4s.speech.AudioMeta AudioMeta]]. Write it out with
 * [[org.llm4s.speech.io.WavFileGenerator.saveAsWav]].
 *
 * With `options.outputFormat = AudioFormat.Mp3` it requests `audio-24khz-48kbitrate-mono-mp3` and returns the
 * MP3 bytes untouched.
 *
 * `options.voice` overrides the configured voice name; `options.language` sets `xml:lang` (default:
 * the locale prefix of the voice name, such as `en-US` or `fil-PH`, else `en-US`); `options.speakingRate` becomes a `prosody` rate.
 *
 * @param config     configuration from [[org.llm4s.speech.config.SpeechConfigLoader.tts]]; `baseUrl` is the
 *                   regional `https://<region>.tts.speech.microsoft.com` endpoint
 * @param httpClient HTTP transport, replaceable in tests
 */
final class AzureTTSClient(config: TTSConfig, httpClient: Llm4sHttpClient = Llm4sHttpClient.create())
    extends TextToSpeech {

  override val name: String = "azure-tts"

  override def synthesize(text: String, options: TTSOptions): Result[GeneratedAudio] =
    for {
      apiKey <- config.currentApiKey()
      // Azure applies every option; their values are checked first, so SSML is never built from a NaN (#3146).
      _     <- OptionChecks.tts(options, name, language = true, speakingRate = true, pitch = true, volume = true)
      input <- CloudSpeechSupport.requireText(text)
      _     <- AzureTTSClient.requireRate(options.speakingRate)
      voice = options.voice.getOrElse(config.voice)
      response <- httpClient.postRaw(
        s"${config.baseUrl}/cognitiveservices/v1",
        Map(
          "Ocp-Apim-Subscription-Key" -> apiKey.reveal,
          "Content-Type"              -> "application/ssml+xml",
          "X-Microsoft-OutputFormat"  -> AzureTTSClient.outputFormat(options.outputFormat),
          "User-Agent"                -> "llm4s"
        ),
        AzureTTSClient.ssml(input, voice, options),
        60.seconds
      )
      audio <- CloudSpeechSupport.rawBody(name, response, apiKey)
      _     <- Either.cond(audio.nonEmpty, (), TTSError.SynthesisFailed("Azure TTS returned an empty audio body"))
    } yield GeneratedAudio(audio, AzureTTSClient.metaFor(options.outputFormat), options.outputFormat)
}

object AzureTTSClient {

  /** Azure's `raw-24khz-16bit-mono-pcm` output: 24 kHz, 16-bit, mono. */
  val PcmMeta: AudioMeta = AudioMeta(sampleRate = 24000, numChannels = 1, bitDepth = 16)

  /**
   * Azure's `audio-24khz-48kbitrate-mono-mp3` output (opt-in); the bytes are returned untouched. The 24 kHz mono
   * labels come from the format name and are not verified against the service; `bitDepth = 0` because MP3 has no
   * sample width.
   */
  val Mp3Meta: AudioMeta = AudioMeta(sampleRate = 24000, numChannels = 1, bitDepth = 0)

  private[tts] val OutputFormat    = "raw-24khz-16bit-mono-pcm"
  private[tts] val Mp3OutputFormat = "audio-24khz-48kbitrate-mono-mp3"

  private[tts] def outputFormat(format: AudioFormat): String =
    if (format == AudioFormat.Mp3) Mp3OutputFormat else OutputFormat

  private[tts] def metaFor(format: AudioFormat): AudioMeta =
    if (format == AudioFormat.Mp3) Mp3Meta else PcmMeta

  /** Azure documents prosody `rate` as a multiplier that "should be within 0.5 to 2 times the original audio". */
  private[tts] val MinRate: Double = 0.5
  private[tts] val MaxRate: Double = 2.0

  private def requireRate(rate: Option[Double]): Result[Unit] =
    rate match {
      case Some(r) if !(r >= MinRate && r <= MaxRate) =>
        Left(ValidationError("speakingRate", s"must be between $MinRate and $MaxRate for Azure TTS, got $r"))
      case _ => Right(())
    }

  private[speech] def ssml(text: String, voice: String, options: TTSOptions): String = {
    val lang = options.language.getOrElse(localeOf(voice))
    // Rate, pitch (in semitones) and volume (dB, as a relative percentage) all go into SSML `prosody` (#3146).
    val attributes = List(
      options.speakingRate.map(rate => s"rate='$rate'"),
      options.pitchSemitones.map(p => s"pitch='${signed(p)}st'"),
      options.volumeGainDb.map(db => s"volume='${signed((math.pow(10, db / 20) - 1) * 100)}%'")
    ).flatten
    val body =
      if (attributes.isEmpty) escapeXml(text)
      else s"<prosody ${attributes.mkString(" ")}>${escapeXml(text)}</prosody>"
    s"<speak version='1.0' xml:lang='${escapeXml(lang)}'><voice name='${escapeXml(voice)}'>$body</voice></speak>"
  }

  /** `v` with an explicit sign and at most two decimals, as SSML's relative values are written: `+2`, `-3.5`. */
  private def signed(v: Double): String = {
    val rounded = BigDecimal(v).setScale(2, BigDecimal.RoundingMode.HALF_UP).bigDecimal.stripTrailingZeros.toPlainString
    if (v >= 0) s"+$rounded" else rounded
  }

  /**
   * `en-US-JennyNeural` is `en-US` and `fil-PH-AngeloNeural` is `fil-PH`: a 2- or 3-letter lowercase language and a
   * 2-letter uppercase region. Anything without such a locale prefix defaults to `en-US`.
   */
  private def localeOf(voice: String): String =
    voice match {
      case VoiceLocale(locale) => locale
      case _                   => "en-US"
    }

  private val VoiceLocale = """([a-z]{2,3}-[A-Z]{2})(?:-.*)?""".r

  /**
   * `s` as XML 1.0 text or a quoted attribute value (#3973): markup escaped, tab, LF and CR kept, and every other
   * character XML cannot hold (a C0 control such as the vertical tab Word writes for a line break, a lone surrogate,
   * U+FFFE, U+FFFF) replaced by a space, so Azure is never sent a document it refuses and the words on either side
   * stay apart. A surrogate pair is one supplementary character and is kept.
   */
  private def escapeXml(s: String): String = {
    val sb = new StringBuilder(s.length)
    s.codePoints().forEach { cp =>
      cp match {
        case '&'                => sb.append("&amp;")
        case '<'                => sb.append("&lt;")
        case '>'                => sb.append("&gt;")
        case '"'                => sb.append("&quot;")
        case '\''               => sb.append("&apos;")
        case '\t' | '\n' | '\r' => sb.append(cp.toChar)
        case c if isXmlChar(c)  => sb.appendAll(Character.toChars(c))
        case _                  => sb.append(' ')
      }
    }
    sb.toString
  }

  /** XML 1.0's `Char` production, less tab, LF and CR, which [[escapeXml]] matches first. */
  private def isXmlChar(c: Int): Boolean =
    (c >= 0x20 && c <= 0xd7ff) || (c >= 0xe000 && c <= 0xfffd) || (c >= 0x10000 && c <= 0x10ffff)
}
