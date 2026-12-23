package org.llm4s.speech

import org.llm4s.error.ValidationError
import org.llm4s.security.Secret
import org.llm4s.speech.config.{ STTConfig, TTSConfig }
import org.llm4s.speech.io.AudioDecoding
import org.llm4s.speech.stt.{ STTOptions, VoskSpeechToText, WhisperSpeechToText }
import org.llm4s.speech.stt.provider.{ AzureSTTClient, OpenAISTTClient }
import org.llm4s.speech.tts.TTSOptions
import org.llm4s.speech.tts.provider.{ AzureTTSClient, ElevenLabsTTSClient, OpenAITTSClient }
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** Options are applied where a backend supports them and refused where it does not, never dropped (#3146). */
class SpeechOptionsSupportSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val tts = TTSConfig("openai", "tts-1", "alloy", Secret("sk-options-key-01"), "https://tts.example")
  private val stt = STTConfig("openai", "whisper-1", Secret("sk-options-key-01"), "https://stt.example")
  private val pcm = Array.fill[Byte](3200)(0)

  private def refused(result: Either[org.llm4s.error.LLMError, ?], option: String) = {
    val e = result.left.value
    e shouldBe a[ValidationError]
    e.message should include(option)
  }

  "OpenAI TTS" should "refuse language, pitch and volume, which its API cannot take" in {
    val http = new StubHttpClient(body = Array[Byte](1, 2))
    val c    = new OpenAITTSClient(tts, http)
    refused(c.synthesize("hi", TTSOptions(language = Some("fr"))), "language")
    refused(c.synthesize("hi", TTSOptions(pitchSemitones = Some(2.0))), "pitchSemitones")
    refused(c.synthesize("hi", TTSOptions(volumeGainDb = Some(3.0))), "volumeGainDb")
    http.requests shouldBe empty
  }

  "ElevenLabs TTS" should "send speed and language_code, check the speed range, and refuse pitch" in {
    val http = new StubHttpClient(body = Array[Byte](1, 2))
    new ElevenLabsTTSClient(tts, http).synthesize("hi", TTSOptions(speakingRate = Some(1.1), language = Some("de-DE")))
    val body = ujson.read(http.only.text)
    body("voice_settings")("speed").num shouldBe 1.1
    body("language_code").str shouldBe "de"
    refused(new ElevenLabsTTSClient(tts, http).synthesize("hi", TTSOptions(speakingRate = Some(2.0))), "speakingRate")
    refused(
      new ElevenLabsTTSClient(tts, http).synthesize("hi", TTSOptions(pitchSemitones = Some(1.0))),
      "pitchSemitones"
    )
  }

  "Azure TTS" should "put rate, pitch and volume into SSML prosody" in {
    val ssml = AzureTTSClient.ssml(
      "hi",
      "en-US-JennyNeural",
      TTSOptions(speakingRate = Some(1.2), pitchSemitones = Some(-2.0), volumeGainDb = Some(6.0))
    )
    ssml should include("rate='1.2'")
    ssml should include("pitch='-2st'")
    ssml should include("volume='+99.53%'")
  }

  "The STT backends" should "refuse options they cannot honour, and diarization everywhere" in {
    val http  = StubHttpClient.json(200, """{"text":"hi"}""")
    val audio = AudioInput.BytesAudio(pcm, 16000)
    refused(
      new OpenAISTTClient(stt, http).transcribe(audio, STTOptions(confidenceThreshold = 0.5)),
      "confidenceThreshold"
    )
    refused(new OpenAISTTClient(stt, http).transcribe(audio, STTOptions(diarization = true)), "diarization")
    val azure = new AzureSTTClient(stt, http)
    refused(azure.transcribe(audio, STTOptions(enableTimestamps = true)), "enableTimestamps")
    refused(azure.transcribe(audio, STTOptions(prompt = Some("names"))), "prompt")
    refused(new VoskSpeechToText(Some("/no/such/model")).transcribe(audio, STTOptions(prompt = Some("x"))), "prompt")
    new OpenAISTTClient(stt, http).transcribe(audio, STTOptions(language = Some("english"))).isLeft shouldBe true
    http.requests shouldBe empty
  }

  "A confidence threshold" should "leave no words when none passes, instead of all of them" in {
    val words =
      """{"text":"a b","segments":[{"words":[{"word":"a","start":0,"end":1,"probability":0.2},{"word":"b","start":1,"end":2,"probability":0.3}]}]}"""
    WhisperSpeechToText.parseOutput(words, STTOptions(confidenceThreshold = 0.9)).text shouldBe ""
    WhisperSpeechToText.parseOutput(words, STTOptions(confidenceThreshold = 0.9)).timestamps shouldBe empty
    val segment =
      VoskSpeechToText.parseSegment("""{"text":"a b","result":[{"word":"a","start":0,"end":1,"conf":0.2}]}""")
    val vosk = scala.util.Try(VoskSpeechToText.buildTranscription(Seq(segment), STTOptions(confidenceThreshold = 0.9)))
    vosk.isFailure shouldBe true // empty text: Transcription refuses it, so the engine reports a failure
    VoskSpeechToText.buildTranscription(Seq(segment), STTOptions(language = Some("fr"))).language shouldBe None
  }

  "AzureSTTClient.prepare" should "say how long a too-long recording is with a point, whatever the default locale is" in {
    val tooLong  = AudioInput.BytesAudio(new Array[Byte](246), 2) // 16-bit mono at 2 Hz: 61.5 s
    val previous = java.util.Locale.getDefault
    val refused =
      try {
        java.util.Locale.setDefault(java.util.Locale.forLanguageTag("de-DE")) // German writes 61,5
        AzureSTTClient.prepare(tooLong)
      } finally java.util.Locale.setDefault(previous)
    refused.left.value.message should include("is 61.5 s long; Azure's short-audio endpoint takes at most 60 s")
  }

  "A TTS client's PCM" should "reach every STT backend's input path as valid audio" in {
    val ttsPcm = AudioInput.BytesAudio(Array.fill[Byte](24000 * 2)(1), 24000)
    AudioDecoding.isWav(AudioDecoding.uploadBytes(ttsPcm).value) shouldBe true
    val azure = AudioDecoding.parseWav(AzureSTTClient.prepare(ttsPcm).value).get.value
    azure.meta shouldBe AudioMeta(16000, 1, 16)
    val http = StubHttpClient.json(200, """{"text":"hi"}""")
    new OpenAISTTClient(stt, http).transcribe(ttsPcm).isRight shouldBe true
    AudioDecoding.isWav(http.only.fileContents("file")) shouldBe true
  }

  "Vosk's input preparation" should "keep leading silence, so word times stay relative to the input's start" in {
    // 2 s of silence, then 0.5 s of a loud square wave, 16 kHz mono 16-bit.
    val silence = Array.fill[Byte](2 * 16000 * 2)(0)
    val tone =
      Array.tabulate[Byte](8000 * 2)(i => if (i % 2 == 0) 0 else (if ((i / 40) % 2 == 0) 0x40 else 0xc0).toByte)
    val wav = AudioDecoding.toWav(AudioDecoding.Pcm(silence ++ tone, AudioMeta(16000, 1, 16))).value
    val pcm = VoskSpeechToText.prepare(AudioInput.BytesAudio(wav, 16000), 16000).value
    pcm.length shouldBe silence.length + tone.length
    pcm.take(silence.length).forall(_ == 0) shouldBe true
    // A recognizer word at sample n of this stream is at n / 16000 s of the input: the first loud sample is at 2 s.
    (pcm.indexWhere(_ != 0) / 2).toDouble / 16000 shouldBe 2.0 +- 0.001
  }

  "Every TTS backend" should "refuse a NaN or infinite rate, pitch or volume with a ValidationError, never an exception" in {
    val http     = new StubHttpClient(body = Array[Byte](1, 2))
    val azureCfg = tts.copy(provider = "azure", voice = "en-US-JennyNeural")
    val engines = Seq(
      new AzureTTSClient(azureCfg, http),
      new OpenAITTSClient(tts, http),
      new ElevenLabsTTSClient(tts, http),
      new org.llm4s.speech.tts.Tacotron2TextToSpeech(Seq("llm4s-no-such-tts-cli"))
    )
    for {
      engine <- engines
      bad    <- Seq(Double.NaN, Double.PositiveInfinity, Double.NegativeInfinity)
      (name, options) <- Seq(
        "speakingRate"   -> TTSOptions(speakingRate = Some(bad)),
        "pitchSemitones" -> TTSOptions(pitchSemitones = Some(bad)),
        "volumeGainDb"   -> TTSOptions(volumeGainDb = Some(bad))
      )
    } withClue(s"${engine.name} $name=$bad")(refused(engine.synthesize("hi", options), name))
    refused(
      new AzureTTSClient(azureCfg, http).synthesize("hi", TTSOptions(volumeGainDb = Some(1000.0))),
      "volumeGainDb"
    )
    http.requests shouldBe empty
  }

  it should "refuse a speaking rate of 0 or below with a ValidationError, never running the engine" in {
    val http     = new StubHttpClient(body = Array[Byte](1, 2))
    val azureCfg = tts.copy(provider = "azure", voice = "en-US-JennyNeural")
    val engines = Seq(
      new AzureTTSClient(azureCfg, http),
      new OpenAITTSClient(tts, http),
      new ElevenLabsTTSClient(tts, http),
      new org.llm4s.speech.tts.Tacotron2TextToSpeech(Seq("llm4s-no-such-tts-cli"))
    )
    for {
      engine <- engines
      bad    <- Seq(0.0, -0.0, -1.0)
    } withClue(s"${engine.name} speakingRate=$bad") {
      val e = engine.synthesize("hi", TTSOptions(speakingRate = Some(bad))).left.value
      e shouldBe a[ValidationError]
      e.message should include("speakingRate")
      e.message should include("greater than 0")
    }
    http.requests shouldBe empty
  }
}
