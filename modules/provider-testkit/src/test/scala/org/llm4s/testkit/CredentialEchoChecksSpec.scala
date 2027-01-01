package org.llm4s.testkit

import org.llm4s.error.{ AuthenticationError, LLMError }
import org.llm4s.testkit.CredentialEchoChecks.*
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.net.URI
import java.net.http.{ HttpClient, HttpRequest, HttpResponse }

/**
 * The credential-echo check passes for an error that hides the key, and fails for each way a
 * client can leak it - or prove nothing. Every credential-echo spec relies on it.
 */
class CredentialEchoChecksSpec extends AnyWordSpec with Matchers:

  // `/` and `+` make the URL-encoded form differ from the raw one, so each is checked on its own.
  private val apiKey  = "sk-a/b+c"
  private val encoded = "sk-a%2Fb%2Bc"

  private val http = HttpClient.newHttpClient()

  private def post(baseUrl: String): String =
    val request = HttpRequest.newBuilder(URI.create(s"$baseUrl/")).POST(HttpRequest.BodyPublishers.noBody()).build()
    http.send(request, HttpResponse.BodyHandlers.ofString()).body

  private def error(details: String): Either[LLMError, String] =
    Left(AuthenticationError(ProviderId("acme"), details))

  private def failureOf(check: => Any): String =
    intercept[AssertionError](check).getMessage

  "echoBody" should {

    "be JSON that repeats the key raw and URL-encoded" in {
      val body = echoBody(apiKey)
      body should include(apiKey)
      body should include(encoded)
      ujson.read(body)("error")("raw").str shouldBe apiKey
      ujson.read(body)("error")("nested").str should include(apiKey)
    }
  }

  "assertHidesKey" should {

    "pass for an error that holds neither form of the key" in {
      noException should be thrownBy assertHidesKey(apiKey, error("invalid API key"))
    }

    "fail for an error that holds the raw key" in {
      failureOf(assertHidesKey(apiKey, error(s"invalid key $apiKey"))) should include("credential echoed")
    }

    "fail for an error that holds only the URL-encoded key" in {
      failureOf(assertHidesKey(apiKey, error(s"rejected ?key=$encoded"))) should include("credential echoed")
    }

    "fail for a Right" in {
      failureOf(assertHidesKey(apiKey, Right("a reply"))) should include("expected an error")
    }
  }

  "assertNotEchoed" should {

    "pass for a call that reaches the server and returns a redacted error" in {
      noException should be thrownBy assertNotEchoed(apiKey) { baseUrl =>
        post(baseUrl)
        error("invalid API key")
      }
    }

    "fail for a call that never reaches the server" in {
      failureOf(assertNotEchoed(apiKey)(_ => error("invalid API key"))) should include("never reached the server")
    }

    "fail for a call that puts the response body into its error" in {
      failureOf(assertNotEchoed(apiKey)(baseUrl => error(post(baseUrl)))) should include("credential echoed")
    }
  }
