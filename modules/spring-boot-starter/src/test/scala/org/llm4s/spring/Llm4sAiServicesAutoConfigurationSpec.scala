package org.llm4s.spring

import org.llm4s.javaapi.{ JLlmClient, JLlmClientTestFactory }
import org.llm4s.javaapi.services.ChatMemoryStore
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model._
import org.llm4s.spring.aiservices.app.{ Greeter, GreeterApplication }
import org.llm4s.spring.aiservices.memory.Chat
import org.llm4s.spring.aiservices.tools.{ Forecaster, WeatherTools }
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.assertj.AssertableApplicationContext
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.{ Bean, Configuration }

import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue

object Llm4sAiServicesAutoConfigurationSpec {

  /**
   * A model that, offered tools and with no tool result yet, asks for the weather in Paris; answers a tool result with
   * `tool said: <result>`; and answers anything else with `echo: <the user's last message>`. It records each request.
   */
  final class EchoModel {
    val sent: ConcurrentLinkedQueue[Conversation] = new ConcurrentLinkedQueue[Conversation]()

    private def reply(message: AssistantMessage): Result[Completion] =
      Right(Completion("id", Instant.EPOCH, ModelName("m"), message))

    val client: LLMClient = new LLMClient {
      override def complete(c: Conversation, o: CompletionOptions): Result[Completion] = {
        sent.add(c)
        c.messages.lastOption match {
          case Some(t: ToolMessage) => reply(AssistantMessage(s"tool said: ${t.content}"))
          case _ if o.tools.nonEmpty =>
            reply(
              AssistantMessage(
                text = None,
                toolCalls = Seq(ToolCall(ToolCallId("c1"), "weather", ujson.Obj("city" -> "Paris")))
              )
            )
          case last => reply(AssistantMessage(s"echo: ${last.map(_.content).getOrElse("")}"))
        }
      }
      override def streamComplete(c: Conversation, o: CompletionOptions)(f: StreamedChunk => Unit): Result[Completion] =
        complete(c, o)
      override def contextWindow: Int     = 4096
      override def reserveCompletion: Int = 512
    }
  }

  @Configuration
  class EchoModelConfig {
    @Bean
    def echoModel(): EchoModel = new EchoModel

    @Bean
    def llm4sClient(model: EchoModel): JLlmClient = JLlmClientTestFactory.create(model.client)
  }

  @Configuration
  class WeatherToolsConfig {
    @Bean
    def weatherTools(): WeatherTools = new WeatherTools
  }

  @Configuration
  class ChatStoreConfig {
    @Bean
    def chatStore(): ChatMemoryStore = ChatMemoryStore.inMemory()
  }

  @Configuration
  class NoToolsConfig {
    @Bean
    def noTools(): org.llm4s.spring.aiservices.badtool.NoTools = new org.llm4s.spring.aiservices.badtool.NoTools
  }

  /** A configuration that only applies when a Greeter bean is defined, as another auto-configuration might be. */
  @org.springframework.boot.autoconfigure.AutoConfiguration(after = Array(classOf[Llm4sAiServicesAutoConfiguration]))
  @org.springframework.boot.autoconfigure.condition.ConditionalOnBean(Array(classOf[Greeter]))
  class NeedsGreeterAutoConfiguration {
    @Bean
    def greeterSeen(): String = "seen"
  }

  /** An unrelated bean that already has the name the Greeter service would take. */
  @Configuration
  class GreeterNameTakenConfig {
    @Bean
    def greeter(): String = "not a service"
  }

  /** The application's own Greeter, which the starter must leave alone. */
  final class OwnGreeter extends Greeter {
    override def greet(name: String): String = s"hello from my own bean, $name"
  }

  @Configuration
  class OwnGreeterConfig {
    @Bean
    def myGreeter(): Greeter = new OwnGreeter
  }
}

/**
 * `@AiService` discovery (#2784): an annotated interface is built with the context's client and injected like any
 * bean, from the application's packages or `llm4s.ai-services.base-packages`, with its tools and memory-store beans;
 * a mistake fails startup; an application's own bean, `llm4s.ai-services.enabled=false` and `llm4s.enabled=false`
 * each keep the starter from building one.
 */
class Llm4sAiServicesAutoConfigurationSpec extends AnyFlatSpec with Matchers {
  import Llm4sAiServicesAutoConfigurationSpec._

  private val Fixtures = "org.llm4s.spring.aiservices"

  private val runner = new ApplicationContextRunner()
    .withConfiguration(
      AutoConfigurations.of(classOf[Llm4sAutoConfiguration], classOf[Llm4sAiServicesAutoConfiguration])
    )
    .withUserConfiguration(classOf[EchoModelConfig])

  private def scanning(pkg: String) = runner.withPropertyValues(s"llm4s.ai-services.base-packages=$Fixtures.$pkg")

  private def failure(ctx: AssertableApplicationContext): String =
    Iterator
      .iterate[Throwable](ctx.getStartupFailure)(_.getCause)
      .takeWhile(_ != null)
      .map(e => String.valueOf(e.getMessage))
      .mkString("\n")

  "Llm4sAiServicesAutoConfiguration" should "build an @AiService interface of the application's own package and inject it by type" in {
    runner.withUserConfiguration(classOf[GreeterApplication]).run { ctx =>
      ctx.getStartupFailure shouldBe null
      ctx.getBeanNamesForType(classOf[Greeter]).toSeq shouldBe Seq("greeter")
      ctx.getBean(classOf[Greeter]).greet("Ada") shouldBe "echo: Ada"
      ctx.getBean(classOf[EchoModel]).sent.size shouldBe 1
    }
  }

  it should "scan llm4s.ai-services.base-packages instead, with their subpackages" in {
    runner.withPropertyValues(s"llm4s.ai-services.base-packages=$Fixtures.app").run { ctx =>
      ctx.getStartupFailure shouldBe null
      ctx.getBean(classOf[Greeter]).greet("Grace") shouldBe "echo: Grace"
    }
    // the parent package holds every fixture, the broken ones included: their failures prove they were found
    runner.withPropertyValues(s"llm4s.ai-services.base-packages=$Fixtures").run { ctx =>
      ctx.getStartupFailure should not be null
    }
  }

  it should "register nothing in a context with no application package and no base package" in {
    runner.run { ctx =>
      ctx.getStartupFailure shouldBe null
      ctx.getBeanNamesForType(classOf[Greeter]) shouldBe empty
    }
  }

  it should "give the service its tools beans, so the model's tool call runs" in {
    scanning("tools").withUserConfiguration(classOf[WeatherToolsConfig]).run { ctx =>
      ctx.getStartupFailure shouldBe null
      ctx.getBean(classOf[Forecaster]).forecast("Weather in Paris?") shouldBe "tool said: sunny in Paris"
    }
  }

  it should "fail startup when a tools type is not a bean of the context" in {
    scanning("tools").run(ctx => failure(ctx) should include(classOf[WeatherTools].getName))
  }

  it should "hand the tools bean to the builder, which refuses one with no @Tool method" in {
    scanning("badtool").withUserConfiguration(classOf[NoToolsConfig]).run { ctx =>
      ctx.getStartupFailure should not be null
      failure(ctx) should include("advisor")
    }
  }

  it should "keep a @MemoryId service's conversations in the named ChatMemoryStore bean" in {
    scanning("memory").withUserConfiguration(classOf[ChatStoreConfig]).run { ctx =>
      ctx.getStartupFailure shouldBe null
      ctx.getBean(classOf[Chat]).chat("c-1", "hi") shouldBe "echo: hi"
      ctx.getBean("chatStore", classOf[ChatMemoryStore]).load("c-1").size shouldBe 1
      ctx.getBean("chatStore", classOf[ChatMemoryStore]).load("c-2") shouldBe empty
    }
  }

  it should "fail startup naming the method when the interface is refused" in {
    scanning("broken").run { ctx =>
      ctx.getStartupFailure should not be null
      failure(ctx) should include("answer")
    }
  }

  it should "fail startup when @AiService is on a class" in {
    scanning("notinterface").run(ctx => failure(ctx) should include("@AiService is for interfaces"))
  }

  it should "let a @ConditionalOnBean on the service's type match it before anything is built" in {
    // conditions run while the configuration is read, with no bean built yet: the definition alone must name the type
    new ApplicationContextRunner()
      .withConfiguration(
        AutoConfigurations.of(
          classOf[Llm4sAutoConfiguration],
          classOf[Llm4sAiServicesAutoConfiguration],
          classOf[NeedsGreeterAutoConfiguration]
        )
      )
      .withUserConfiguration(classOf[EchoModelConfig], classOf[GreeterApplication])
      .run { ctx =>
        ctx.getStartupFailure shouldBe null
        ctx.containsBean("greeterSeen") shouldBe true
      }
  }

  it should "build two services of the same simple name, the second under its fully qualified name" in {
    scanning("clash").run { ctx =>
      ctx.getStartupFailure shouldBe null
      val a = ctx.getBean(classOf[org.llm4s.spring.aiservices.clash.a.Helper])
      val b = ctx.getBean(classOf[org.llm4s.spring.aiservices.clash.b.Helper])
      a.help("one") shouldBe "echo: one"
      b.help("two") shouldBe "echo: two"
      (ctx.getBeanNamesForType(classOf[org.llm4s.spring.aiservices.clash.a.Helper]).toSeq ++
        ctx.getBeanNamesForType(classOf[org.llm4s.spring.aiservices.clash.b.Helper]).toSeq).toSet shouldBe
        Set("helper", "org.llm4s.spring.aiservices.clash.b.Helper")
    }
  }

  it should "take the fully qualified name when an unrelated bean has the service's" in {
    runner.withUserConfiguration(classOf[GreeterApplication], classOf[GreeterNameTakenConfig]).run { ctx =>
      ctx.getStartupFailure shouldBe null
      ctx.getBean("greeter") shouldBe "not a service"
      ctx.getBeanNamesForType(classOf[Greeter]).toSeq shouldBe Seq(classOf[Greeter].getName)
      ctx.getBean(classOf[Greeter]).greet("Ada") shouldBe "echo: Ada"
    }
  }

  it should "build a service that another service extends, not mistake the other's bean for the application's" in {
    scanning("inherit").run { ctx =>
      ctx.getStartupFailure shouldBe null
      ctx.containsBean("parent") shouldBe true
      ctx.containsBean("child") shouldBe true
      ctx.getBean("parent", classOf[org.llm4s.spring.aiservices.inherit.Parent]).ask("q") shouldBe "echo: q"
      ctx.getBean(classOf[org.llm4s.spring.aiservices.inherit.Child]).ask("r") shouldBe "echo: r"
    }
  }

  it should "fail startup on a composed annotation carrying @AiService, rather than register the annotation" in {
    scanning("composed").run(ctx => failure(ctx) should include("a composed annotation is not supported"))
  }

  it should "not take an interface annotated only through a composed annotation for a service" in {
    // the old filter matched it through the meta-annotation, and building it then failed on a missing @AiService
    scanning("composeduse").run { ctx =>
      ctx.getStartupFailure shouldBe null
      ctx.getBeanNamesForType(classOf[org.llm4s.spring.aiservices.composeduse.Clerk]) shouldBe empty
    }
  }

  it should "leave a service to the application's own bean of its type" in {
    runner.withUserConfiguration(classOf[GreeterApplication], classOf[OwnGreeterConfig]).run { ctx =>
      ctx.getStartupFailure shouldBe null
      ctx.getBeanNamesForType(classOf[Greeter]).toSeq shouldBe Seq("myGreeter")
      ctx.getBean(classOf[Greeter]).greet("Ada") shouldBe "hello from my own bean, Ada"
      ctx.getBean(classOf[EchoModel]).sent shouldBe empty
    }
  }

  it should "build nothing with llm4s.ai-services.enabled=false or llm4s.enabled=false" in {
    for (off <- Seq("llm4s.ai-services.enabled=false", "llm4s.enabled=false"))
      withClue(off) {
        runner.withUserConfiguration(classOf[GreeterApplication]).withPropertyValues(off).run { ctx =>
          ctx.getStartupFailure shouldBe null
          ctx.getBeanNamesForType(classOf[Greeter]) shouldBe empty
        }
      }
  }

  it should "be ordered after Llm4sAutoConfiguration, so the client bean is already defined" in {
    val meta = classOf[Llm4sAiServicesAutoConfiguration].getAnnotation(
      classOf[org.springframework.boot.autoconfigure.AutoConfiguration]
    )
    meta.after().toSeq should contain(classOf[Llm4sAutoConfiguration])
  }
}
