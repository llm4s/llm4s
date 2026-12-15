package org.llm4s.spring

import org.llm4s.llmconnect.config.OpenAIConfig
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.Locale

/**
 * The starter reads provider names and property keys the same way under any default locale (#3974): under Turkish,
 * `I` lower-cases to the dotless `ı` and `i` upper-cases to the dotted `İ`.
 */
class SpringLocaleIndependenceSpec extends AnyFlatSpec with Matchers {

  private val turkish = Locale.forLanguageTag("tr")

  private def withLocale[T](locale: Locale)(thunk: => T): T = {
    val previous = Locale.getDefault
    try {
      Locale.setDefault(locale)
      thunk
    } finally Locale.setDefault(previous)
  }

  private def props(provider: String): Llm4sProperties = {
    val p = new Llm4sProperties
    p.provider = provider
    p.model = "gpt-4o"
    p.apiKey = "sk-test"
    p
  }

  "the test setup" should "case-convert I and i as Turkish does" in withLocale(turkish) {
    "I".toLowerCase shouldBe "ı"
    "i".toUpperCase shouldBe "İ"
  }

  "ProviderConfigParser.parse" should "read llm4s.provider=OpenAI under a Turkish default locale" in withLocale(
    turkish
  ) {
    val result = ProviderConfigParser.parse(props("OpenAI"))
    result.isSuccess shouldBe true
    result.get() shouldBe an[OpenAIConfig]
  }

  "SpringProviderSource.camel" should "camel-case a segment starting with i under a Turkish default locale" in
    withLocale(turkish) {
      SpringProviderSource.camel("project-id") shouldBe "projectId"
      SpringProviderSource.camel("space_id") shouldBe "spaceId"
      SpringProviderSource.camel("model-id") shouldBe "modelId"
    }

  "SpringProviderSource.looksSecret" should "know an upper-case credential name under a Turkish default locale" in
    withLocale(turkish) {
      SpringProviderSource.looksSecret("AUTHORIZATION") shouldBe true
      SpringProviderSource.looksSecret("CLIENT_CREDENTIAL") shouldBe true
      SpringProviderSource.looksSecret("TOKEN_URL") shouldBe false
    }
}
