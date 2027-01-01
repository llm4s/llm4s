package org.llm4s.micronaut

import io.micronaut.inject.qualifiers.Qualifiers
import org.llm4s.javaapi.{ FakeLlmClient, JLlmClient }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.jdk.CollectionConverters.*

class ClientBeansSpec extends AnyFlatSpec with Matchers with MicronautSupport {

  private def named(name: String) = Qualifiers.byName[JLlmClient](name)

  "The default client" should "be the only section's, built with that section's settings" in withStub() { stub =>
    withContext(section("main", "small", stub) + ("llm4s.providers.main.headers.X-Team-Id" -> "team-7")) { context =>
      client(context).complete("Hi").get() shouldBe "Hello from the stub"
      stub.models shouldBe List("small")
      stub.lastHeader("X-Team-Id") shouldBe Some("team-7")
    }
  }

  it should "be the section llm4s.default-provider names, each section being a @Named bean" in withStub() { stub =>
    val sections = section("main", "small", stub) ++ section("big-one", "large", stub)
    withContext(sections + ("llm4s.default-provider" -> "main")) { context =>
      client(context).complete("Hi").isSuccess shouldBe true
      context.getBean(classOf[JLlmClient], named("big-one")).complete("Hi").isSuccess shouldBe true
      stub.models shouldBe List("small", "large")
      (context.getBean(classOf[JLlmClient], named("main")) should be).theSameInstanceAs(client(context))
    }
  }

  it should "work for a section called default, and for one written in camel case" in withStub() { stub =>
    val sections = section("default", "small", stub) ++ section("bigOne", "large", stub)
    withContext(sections + ("llm4s.defaultProvider" -> "default")) { context =>
      client(context).complete("Hi").isSuccess shouldBe true
      context.getBean(classOf[JLlmClient], named("big-one")).complete("Hi").isSuccess shouldBe true
      stub.models shouldBe List("small", "large")
    }
  }

  it should "say which property to set when several sections are there and none is the default" in withStub() { stub =>
    withContext(section("one", "a", stub) ++ section("two", "b", stub)) { context =>
      val message = messages(intercept[Exception](client(context)))
      message should include("llm4s.default-provider")
      message should include("one, two")
      context.getBean(classOf[JLlmClient], named("two")).complete("Hi").isSuccess shouldBe true
    }
  }

  it should "say which properties to set when no section is there" in
    withContext(Map.empty) { context =>
      messages(intercept[Exception](client(context))) should include("llm4s.providers.<name>.provider")
    }

  it should "name the section it cannot be built from" in
    withContext(Map("llm4s.providers.main.provider" -> "nobody", "llm4s.providers.main.model" -> "m")) { context =>
      val message = messages(intercept[Exception](client(context)))
      message should include("llm4s.providers.main")
      message should include("nobody")
    }

  it should "not need the settings of a section that is not used" in withStub() { stub =>
    val unused = Map(
      "llm4s.providers.unused.provider" -> "ollama",
      "llm4s.providers.unused.model"    -> "${NO_SUCH_VARIABLE_ANYWHERE}"
    )
    withContext(section("main", "small", stub) ++ unused + ("llm4s.default-provider" -> "main")) { context =>
      client(context).complete("Hi").isSuccess shouldBe true
    }
  }

  it should "be closed when the context stops" in withStub() { stub =>
    val kept = withContext(section("main", "small", stub)) { context =>
      client(context).completeAsync("Hi").get() shouldBe "Hello from the stub"
      client(context)
    }
    intercept[Exception](kept.completeAsync("Hi").get())
    stub.models should have size 1
  }

  it should "not be there with llm4s.enabled=false" in withStub() { stub =>
    withContext(section("main", "small", stub) + ("llm4s.enabled" -> "false")) { context =>
      context.containsBean(classOf[JLlmClient]) shouldBe false
    }
  }

  "An application's own client" should "replace the default one with @Replaces" in withStub() { stub =>
    withContext(section("main", "small", stub) + ("spec.replaced-client" -> "true")) { context =>
      client(context).complete("Hi").get() shouldBe "The application's own"
      stub.models shouldBe empty
    }
  }

  "A FakeLlmClient bean" should "answer for the default client and every named one" in withStub() { stub =>
    val fake     = FakeLlmClient.replying("one", "two")
    val sections = section("main", "small", stub) ++ section("other", "large", stub)
    withContext(sections + ("llm4s.default-provider" -> "main"), singletons = Seq(fake)) { context =>
      client(context).complete("First").get() shouldBe "one"
      context.getBean(classOf[JLlmClient], named("other")).complete("Second").get() shouldBe "two"
      fake.prompts().asScala.toList shouldBe List("First", "Second")
      stub.models shouldBe empty
    }
  }

  it should "need no configured section" in
    withContext(Map.empty, singletons = Seq(FakeLlmClient.replying("one"))) { context =>
      client(context).complete("First").get() shouldBe "one"
    }
}
