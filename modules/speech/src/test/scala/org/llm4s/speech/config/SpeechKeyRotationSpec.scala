package org.llm4s.speech.config

import org.llm4s.error.AuthenticationError
import org.llm4s.llmconnect.auth.ApiKeyProvider
import org.llm4s.security.Secret
import org.llm4s.speech.StubHttpClient
import org.llm4s.speech.tts.provider.OpenAITTSClient
import org.llm4s.types.ProviderModelTypes.{ ApiKey, ProviderId }
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import pureconfig.ConfigSource

import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, Path }
import java.util.concurrent.atomic.AtomicReference

/** A speech client asks its `ApiKeyProvider` for the key on every request, and `apiKeyFile` sets one (#3107). */
class SpeechKeyRotationSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val base = TTSConfig("openai", "tts-1", "alloy", Secret(""), "https://api.openai.com")

  "A TTS client" should "send the provider's current key with each request" in {
    val next   = new AtomicReference[Result[ApiKey]](Right(ApiKey("sk-speech-rotated-0001")))
    val keys   = new ApiKeyProvider { def current(): Result[ApiKey] = next.get() }
    val http   = new StubHttpClient(body = Array[Byte](1, 2, 3))
    val client = new OpenAITTSClient(base.withApiKeyProvider(keys), http)

    client.synthesize("one").isRight shouldBe true
    next.set(Right(ApiKey("sk-speech-rotated-0002")))
    client.synthesize("two").isRight shouldBe true
    http.requests.map(_.headers("Authorization")) shouldBe
      Seq("Bearer sk-speech-rotated-0001", "Bearer sk-speech-rotated-0002")

    val refused = AuthenticationError(ProviderId("vault"), "Vault refused the token")
    next.set(Left(refused))
    client.synthesize("three").left.value shouldBe refused
    http.requests.size shouldBe 2
  }

  private def keyFile(content: String): Path = {
    val file = Files.createTempFile("speech-key", ".txt")
    file.toFile.deleteOnExit()
    Files.writeString(file, content, StandardCharsets.UTF_8)
  }

  "SpeechConfigLoader" should "read llm4s.speech.<provider>.apiKeyFile and hand the client a provider over it" in {
    val file = keyFile("sk-speech-file-key-01\n")
    val path = "\"" + file.toString.replace("\\", "\\\\") + "\""
    val tts =
      SpeechConfigLoader.tts("openai/tts-1", ConfigSource.string(s"llm4s.speech.openai.apiKeyFile = $path")).value
    tts.apiKey.reveal shouldBe "sk-speech-file-key-01"
    tts.apiKeyProvider should not be empty
    val stt = SpeechConfigLoader
      .stt("azure/en-US", ConfigSource.string(s"llm4s.speech.azure { apiKeyFile = $path, region = westeurope }"))
      .value
    stt.currentApiKey().value.reveal shouldBe "sk-speech-file-key-01"

    val both = SpeechConfigLoader.tts(
      "openai/tts-1",
      ConfigSource.string(s"""llm4s.speech.openai { apiKeyFile = $path, apiKey = "sk-also-inline-0001" }""")
    )
    both.left.value.message should include("sets both apiKey and apiKeyFile")
    (both.left.value.message should not).include("sk-also-inline-0001")
    SpeechConfigLoader
      .tts("openai/tts-1", ConfigSource.string("llm4s.speech.openai.apiKeyFile = \"/no/such/key-file\""))
      .left
      .value
      .message should include("llm4s.speech.openai.apiKeyFile")
  }

  // #3392: a speech block with no key of its own falls back to the vendor's shared credentials, as every client does
  private def quoted(file: Path): String = "\"" + file.toString.replace("\\", "\\\\") + "\""

  it should "fall back to llm4s.credentials.openai.apiKeyFile, for TTS and STT, re-reading it per request" in {
    val path = quoted(keyFile("sk-shared-file-key-01\n"))
    val conf = ConfigSource.string(s"llm4s.credentials.openai.apiKeyFile = $path")
    val tts  = SpeechConfigLoader.tts("openai/tts-1", conf).value
    tts.apiKey.reveal shouldBe "sk-shared-file-key-01"
    tts.apiKeyProvider should not be empty
    SpeechConfigLoader.stt("openai/whisper-1", conf).value.currentApiKey().value.reveal shouldBe
      "sk-shared-file-key-01"
  }

  it should "fall back to the shared apiKey of OpenAI, ElevenLabs and Azure Speech" in {
    val conf = ConfigSource.string(
      """llm4s.credentials {
        |  openai.apiKey = "sk-shared-openai-01"
        |  elevenlabs.apiKey = "el-shared-01"
        |  azure-speech.apiKey = "az-speech-shared-01"
        |}
        |llm4s.speech.azure.region = westeurope""".stripMargin
    )
    SpeechConfigLoader.tts("openai/tts-1", conf).value.apiKey.reveal shouldBe "sk-shared-openai-01"
    SpeechConfigLoader.tts("elevenlabs/voice-1", conf).value.apiKey.reveal shouldBe "el-shared-01"
    SpeechConfigLoader.tts("azure/en-US-JennyNeural", conf).value.apiKey.reveal shouldBe "az-speech-shared-01"
    SpeechConfigLoader.stt("azure/en-US", conf).value.apiKey.reveal shouldBe "az-speech-shared-01"
  }

  it should "prefer the block's own key to the shared one" in {
    val conf = ConfigSource.string(
      """llm4s.credentials.openai.apiKey = "sk-shared-openai-01"
        |llm4s.speech.openai.apiKey = "sk-speech-own-01"""".stripMargin
    )
    SpeechConfigLoader.tts("openai/tts-1", conf).value.apiKey.reveal shouldBe "sk-speech-own-01"
  }

  it should "never send Azure OpenAI's key (llm4s.credentials.azure) to Azure Speech" in {
    val conf = ConfigSource.string(
      """llm4s.credentials.azure.apiKey = "az-openai-key-01"
        |llm4s.speech.azure.region = westeurope""".stripMargin
    )
    val missing = SpeechConfigLoader.tts("azure/en-US-JennyNeural", conf).left.value.message
    missing should include("AZURE_SPEECH_KEY")
    missing should include("llm4s.speech.azure")
    (missing should not).include("az-openai-key-01")
  }

  it should "name the variable and the block when neither has a key" in {
    val missing = SpeechConfigLoader.tts("openai/tts-1", ConfigSource.string("")).left.value.message
    missing should include("OPENAI_API_KEY")
    missing should include("llm4s.speech.openai")
  }
}
