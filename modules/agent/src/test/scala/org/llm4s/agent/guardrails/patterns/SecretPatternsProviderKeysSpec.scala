package org.llm4s.agent.guardrails.patterns

import org.llm4s.agent.guardrails.GuardrailAction
import org.llm4s.agent.guardrails.builtin.SecretLeakGuardrail
import org.llm4s.agent.guardrails.patterns.SecretPatterns.SecretType
import org.scalatest.funspec.AnyFunSpec
import org.scalatest.matchers.should.Matchers

/**
 * `SecretLeakGuardrail`'s default types cover the keys of the providers llm4s ships that have a recognisable
 * prefix, AWS temporary access key ids and GitHub tokens (#4190): before, a user could paste an OpenRouter, xAI,
 * Groq or Perplexity key, and a model could echo one back, past a guardrail set up to stop exactly that.
 */
class SecretPatternsProviderKeysSpec extends AnyFunSpec with Matchers {

  private val body = "Ab3dEf6hIj9lMn2pQr5tUv8x"

  private val cases: Seq[(SecretType, String, String)] = Seq(
    (SecretType.OpenRouterKey, "sk-or-v1-" + "0123456789abcdef" * 4, "[REDACTED_OPENROUTER_KEY]"),
    (SecretType.XaiKey, "xai-" + body * 3, "[REDACTED_XAI_KEY]"),
    (SecretType.GroqKey, "gsk_" + body * 2, "[REDACTED_GROQ_KEY]"),
    (SecretType.PerplexityKey, "pplx-" + body * 2, "[REDACTED_PERPLEXITY_KEY]"),
    (SecretType.AwsAccessKey, "ASIAIOSFODNN7EXAMPLE", "[REDACTED_AWS_KEY]"),
    (SecretType.GitHubToken, "ghp_" + body + "Yz1BcDeFgHiJ", "[REDACTED_GITHUB_TOKEN]"),
    (SecretType.GitHubToken, "ghu_" + body + "Yz1BcDeFgHiJ", "[REDACTED_GITHUB_TOKEN]"),
    (SecretType.GitHubToken, "github_pat_11ABCDEFG0" + (body + "_Yz1BcDeFgHiJ") * 2, "[REDACTED_GITHUB_TOKEN]")
  )

  describe("SecretPatterns (#4190)") {

    cases.foreach { (secretType, key, placeholder) =>
      it(s"finds ${key.take(9)}... as ${secretType.name}, by default, and masks it whole") {
        val text = s"my key is $key, thanks"
        SecretType.default should contain(secretType)
        SecretPatterns.detect(text).map(m => (m.secretType, m.value)) shouldBe Seq((secretType, key))
        SecretPatterns.redactAll(text) shouldBe s"my key is $placeholder, thanks"
      }
    }

    it("still finds a long-term AKIA key id as an AWS key") {
      SecretPatterns.redactAll("id AKIAIOSFODNN7EXAMPLE ok") shouldBe "id [REDACTED_AWS_KEY] ok"
    }

    it("leaves text that only names a prefix alone") {
      val text = "OpenRouter keys start sk-or-v1-, xAI keys xai-, Groq keys gsk_ and GitHub tokens ghp_"
      SecretPatterns.containsSecret(text, SecretType.all) shouldBe false
    }

    it("lets SecretLeakGuardrail block a pasted OpenRouter key and mask a Groq key in a reply") {
      val openRouter = "sk-or-v1-" + "0123456789abcdef" * 4
      SecretLeakGuardrail().validate(s"use $openRouter please").isLeft shouldBe true
      val groq = "gsk_" + body * 2
      SecretLeakGuardrail(GuardrailAction.Fix).validate(s"your key: $groq") shouldBe
        Right("your key: [REDACTED_GROQ_KEY]")
    }
  }
}
