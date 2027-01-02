package org.llm4s.micronaut

import io.micronaut.inject.qualifiers.Qualifiers
import org.llm4s.javaapi.JLlmClient
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** The `llm4s.*` keys as Micronaut's property sources have them: files, the environment and the application's own. */
class PropertySourcesSpec extends AnyFlatSpec with Matchers with MicronautSupport {

  private def modelAsked(stub: StubModel, properties: Map[String, String])(
    sources: io.micronaut.context.env.PropertySource*
  ): String =
    withContext(properties, sources = sources) { context =>
      client(context).complete("Hi").isSuccess shouldBe true
      stub.models.last
    }

  private def inFile(stub: StubModel) =
    file(
      "llm4s.providers.big-one.provider" -> "ollama",
      "llm4s.providers.big-one.model"    -> "from-file",
      "llm4s.providers.big-one.baseUrl"  -> stub.url
    )

  "An environment variable" should "override a file, whose section it finds by name" in withStub() { stub =>
    modelAsked(stub, Map.empty)(inFile(stub)) shouldBe "from-file"
    modelAsked(stub, Map.empty)(
      inFile(stub),
      environment("LLM4S_PROVIDERS_BIG_ONE_MODEL" -> "from-environment")
    ) shouldBe "from-environment"
  }

  it should "give a setting of more than one word, and add no section of its own" in withStub() { stub =>
    val wrongUrl = "llm4s.providers.big-one.base-url" -> "http://127.0.0.1:1"
    val inFile = file(
      "llm4s.providers.big-one.provider" -> "ollama",
      "llm4s.providers.big-one.model"    -> "m",
      wrongUrl
    )
    withContext(Map.empty, sources = Seq(inFile, environment("LLM4S_PROVIDERS_BIG_ONE_BASE_URL" -> stub.url))) {
      context =>
        // one section, so it is the default; `big-one-base` and the other readings of the name are no sections
        client(context).complete("Hi").isSuccess shouldBe true
        context.getBeansOfType(classOf[JLlmClient]) should have size 2
        def named(section: String) = context.findBean(classOf[JLlmClient], Qualifiers.byName[JLlmClient](section))
        named("big-one").isPresent shouldBe true
        named("big").isPresent shouldBe false
        named("big-one-base").isPresent shouldBe false
    }
  }

  it should "configure a section no file names" in withStub() { stub =>
    modelAsked(stub, Map.empty)(
      environment(
        "LLM4S_PROVIDERS_MAIN_PROVIDER" -> "ollama",
        "LLM4S_PROVIDERS_MAIN_MODEL"    -> "from-environment",
        "LLM4S_PROVIDERS_MAIN_BASE_URL" -> stub.url
      )
    ) shouldBe "from-environment"
  }

  it should "name the default section" in withStub() { stub =>
    modelAsked(stub, section("one", "a", stub) ++ section("two", "b", stub))(
      environment("LLM4S_DEFAULT_PROVIDER" -> "two")
    ) shouldBe "b"
  }

  "A later source" should "win over an earlier one that spells the key another way" in withStub() { stub =>
    List("base-url" -> "baseUrl", "baseUrl" -> "base-url").foreach { (earlier, later) =>
      val wrong = file(s"llm4s.providers.main.$earlier" -> "http://127.0.0.1:1")
      val right = Map(
        "llm4s.providers.main.provider" -> "ollama",
        "llm4s.providers.main.model"    -> "m",
        s"llm4s.providers.main.$later"  -> stub.url
      )
      modelAsked(stub, right)(wrong) shouldBe "m"
    }
  }

  "A placeholder" should "be expanded" in withStub() { stub =>
    val properties = section("main", "${spec.model:unset}", stub)
    modelAsked(stub, properties)() shouldBe "unset"
    modelAsked(stub, properties + ("spec.model" -> "expanded"))() shouldBe "expanded"
  }
}
