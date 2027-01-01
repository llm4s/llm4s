package org.llm4s.llmconnect.provider

import org.llm4s.config.{ Llm4sConfig, ReferenceConfig }
import org.llm4s.http.{ HttpResponse, MockHttpClient }
import org.llm4s.llmconnect.config.OllamaConfig
import org.llm4s.llmconnect.model.{ CompletionOptions, Conversation, ReasoningEffort, UserMessage }
import org.llm4s.model.ModelRegistryService
import org.llm4s.security.KnownSecrets
import org.llm4s.types.ProviderModelTypes.{ BaseUrl, ModelName, ProviderName }
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** A section's `headers`, from `application.conf` to each request the chat client sends (#4570). */
class OllamaHeadersSpec extends AnyFlatSpec with Matchers with EitherValues {

  private given ModelRegistryService = org.llm4s.model.ModelRegistryTestSupport.defaultService()

  private val question  = Conversation(Seq(UserMessage("Hi")))
  private val answer    = """{"message":{"content":"Hello"},"done":true}"""
  private val jsonType  = "Content-Type" -> "application/json"
  private val proxyAuth = Map("Authorization" -> "Bearer t", "X-Team" -> "search")

  private def configured(headers: Map[String, String]): OllamaConfig =
    OllamaConfig(ModelName("llama3.1"), BaseUrl("http://localhost:11434")).withHeaders(headers)

  private def client(http: MockHttpClient, headers: Map[String, String]): OllamaClient =
    new OllamaClient(configured(headers), httpClient = http)

  /** The path and headers of each request `call` makes with `headers` configured. */
  private def sent(headers: Map[String, String])(call: OllamaClient => Any): List[(String, Map[String, String])] = {
    val http = new MockHttpClient(HttpResponse(200, answer))
    call(client(http, headers))
    http.posts.toList.map { case (url, sentHeaders, _) => url.stripPrefix("http://localhost:11434") -> sentHeaders }
  }

  "An ollama section" should "carry its headers to the config" in {
    val section =
      """llm4s.providers.shared {
        |  provider = "ollama"
        |  model    = "llama3.1"
        |  headers { Authorization = "Bearer t", X-Team = "search" }
        |}""".stripMargin

    val config = Llm4sConfig.provider(ReferenceConfig.withEnv(section, Map.empty), ProviderName("shared")).value
    config match {
      case ollama: OllamaConfig => ollama.headers shouldBe proxyAuth
      case other                => fail(s"expected an OllamaConfig, got $other")
    }
  }

  "OllamaClient" should "send the headers with complete" in {
    sent(proxyAuth)(_.complete(question, CompletionOptions()).value) shouldBe List(
      "/api/chat" -> (proxyAuth + jsonType)
    )
  }

  it should "send them with streamComplete" in {
    sent(proxyAuth)(_.streamComplete(question, CompletionOptions())(_ => ()).value) shouldBe
      List("/api/chat" -> (proxyAuth + jsonType))
  }

  it should "send them with validate" in {
    sent(proxyAuth)(_.validate().value) shouldBe List("/api/show" -> (proxyAuth + jsonType))
  }

  it should "send them when it asks the server which think values the model takes" in {
    sent(proxyAuth)(_.complete(question, CompletionOptions().withReasoning(ReasoningEffort.High)).value) shouldBe
      List("/api/show" -> (proxyAuth + jsonType), "/api/chat" -> (proxyAuth + jsonType))
  }

  it should "keep its own Content-Type, whatever the case of the configured one" in {
    Seq("Content-Type", "content-type", "CONTENT-TYPE").foreach { name =>
      sent(Map(name -> "text/plain", "X-Team" -> "search"))(_.validate().value) shouldBe
        List("/api/show" -> Map("X-Team" -> "search", jsonType))
    }
  }

  it should "send only its Content-Type when no header is configured" in {
    sent(Map.empty)(_.validate().value) shouldBe List("/api/show" -> Map(jsonType))
  }

  it should "keep a credential set in code out of the error when a proxy echoes it" in KnownSecrets.isolated {
    val token = "proxy-credential-4570-abcdef"
    val http  = new MockHttpClient(HttpResponse(500, s"""{"error":"upstream refused $token"}"""))

    val error =
      client(http, Map("Authorization" -> s"Bearer $token")).complete(question, CompletionOptions()).left.value

    error.message should include("upstream refused")
    (error.message should not).include(token)
  }
}
