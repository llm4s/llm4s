package org.llm4s.util

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * `Redaction` masks the keys of the providers llm4s ships that have a recognisable prefix, AWS temporary access key
 * ids and GitHub tokens, wherever they appear in free text (#4190). Before, an OpenRouter, xAI, Groq or Perplexity
 * key, an `ASIA...` key id or a GitHub token quoted in an error body or a model's reply was logged in full.
 */
class ProviderKeyDetectorsSpec extends AnyFlatSpec with Matchers {

  private val hex64 = "0123456789abcdef" * 4

  private val keys = Seq(
    "OpenRouter"              -> s"sk-or-v1-$hex64",
    "xAI"                     -> ("xai-" + "Ab3dEf6hIj9lMn2pQr5tUv8x" * 3),
    "Groq"                    -> ("gsk_" + "Ab3dEf6hIj9lMn2pQr5tUv8x" * 2),
    "Perplexity"              -> ("pplx-" + "Ab3dEf6hIj9lMn2pQr5tUv8x" * 2),
    "AWS temporary key id"    -> "ASIAIOSFODNN7EXAMPLE",
    "GitHub classic token"    -> ("ghp_" + "Ab3dEf6hIj9lMn2pQr5tUv8xYz1BcDeFgHiJ"),
    "GitHub OAuth token"      -> ("gho_" + "Ab3dEf6hIj9lMn2pQr5tUv8xYz1BcDeFgHiJ"),
    "GitHub app token"        -> ("ghs_" + "Ab3dEf6hIj9lMn2pQr5tUv8xYz1BcDeFgHiJ"),
    "GitHub fine-grained PAT" -> ("github_pat_11ABCDEFG0" + "Ab3dEf6hIj9lMn2pQr5tUv_8xYz1BcDeFgHiJ" * 2)
  )

  "Redaction.redact" should "mask the key of each provider with a recognisable prefix, whatever surrounds it (#4190)" in {
    val leaked = for {
      (name, key) <- keys
      text <- Seq(
        s"key $key here",
        s"($key)",
        s"x=$key",
        s"\"$key\"",
        s"'$key'",
        s"""{"error": "invalid key $key"}"""
      )
      if Redaction.redact(text).contains(key.drop(12))
    } yield s"$name in: $text"
    leaked shouldBe empty
  }

  it should "keep ordinary text that only starts like a key" in {
    Seq(
      "the sk-or-v1- prefix names an OpenRouter key",
      "xai-grok is a model family",
      "gsk_ and pplx- are key prefixes",
      "ASIA is a continent, ASIAN an adjective",
      "ghp_ starts a GitHub token"
    ).foreach(text => withClue(text)(Redaction.redact(text) shouldBe text))
  }

  "SecretPatterns.AwsAccessKey" should "still find a long-term AKIA key id (#4190)" in {
    SecretPatterns.AwsAccessKey.findFirstIn("id AKIAIOSFODNN7EXAMPLE ok") shouldBe Some("AKIAIOSFODNN7EXAMPLE")
    SecretPatterns.AwsAccessKey.findFirstIn("id ASIAIOSFODNN7EXAMPLE ok") shouldBe Some("ASIAIOSFODNN7EXAMPLE")
  }
}
