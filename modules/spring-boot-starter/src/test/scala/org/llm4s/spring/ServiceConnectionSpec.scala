package org.llm4s.spring

import org.llm4s.javaapi.JLlmClient
import org.llm4s.llmconnect.config.{ OllamaConfig, OpenAIConfig }
import org.llm4s.types.ProviderModelTypes.{ BaseUrl, ModelName }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.boot.testcontainers.service.connection.{ ContainerConnectionSource, ServiceConnection }
import org.springframework.core.annotation.MergedAnnotation
import org.springframework.core.io.support.PropertiesLoaderUtils
import org.springframework.mock.env.MockEnvironment
import org.testcontainers.ollama.OllamaContainer

class ServiceConnectionSpec extends AnyFlatSpec with Matchers {

  private def sourceFor(
    supplier: java.util.function.Supplier[OllamaContainer]
  ): ContainerConnectionSource[OllamaContainer] = {
    val annotation = MergedAnnotation.of(classOf[ServiceConnection])
    val ctor = classOf[ContainerConnectionSource[OllamaContainer]].getDeclaredConstructors
      .find(_.getParameterTypes.exists(_ == classOf[MergedAnnotation[?]]))
      .get
    ctor.setAccessible(true)
    val args: Array[AnyRef] = ctor.getParameterTypes.map {
      case c if c == classOf[String]                         => "ollama": AnyRef
      case c if c == classOf[Class[?]]                       => classOf[OllamaContainer]: AnyRef
      case c if c == classOf[MergedAnnotation[?]]            => annotation: AnyRef
      case c if c == classOf[java.util.function.Supplier[?]] => supplier: AnyRef
      case c if c == java.lang.Boolean.TYPE                  => java.lang.Boolean.FALSE
      case c if c == java.lang.Integer.TYPE                  => java.lang.Integer.valueOf(0)
      case _                                                 => null
    }
    ctor.newInstance(args*).asInstanceOf[ContainerConnectionSource[OllamaContainer]]
  }

  "META-INF/spring.factories" should "register OllamaContainerConnectionDetailsFactory" in {
    val key       = "org.springframework.boot.autoconfigure.service.connection.ConnectionDetailsFactory"
    val urls      = getClass.getClassLoader.getResources("META-INF/spring.factories")
    val factories = scala.collection.mutable.ListBuffer.empty[String]
    while (urls.hasMoreElements) {
      val props = PropertiesLoaderUtils.loadProperties(new org.springframework.core.io.UrlResource(urls.nextElement()))
      Option(props.getProperty(key)).foreach(v => factories ++= v.split(",").map(_.trim))
    }
    factories.toSeq should contain(classOf[OllamaContainerConnectionDetailsFactory].getName)
  }

  "OllamaConnectionDetails" should "expose baseUrl and optional model" in {
    val defaultImpl = new OllamaConnectionDetails {
      override def getBaseUrl(): String = "http://localhost:49152"
    }
    defaultImpl.getBaseUrl() shouldBe "http://localhost:49152"
    defaultImpl.getModel() shouldBe null

    val withModel = OllamaConnectionDetails("http://localhost:49152", Some("qwen2.5:0.5b"))
    withModel.getBaseUrl() shouldBe "http://localhost:49152"
    withModel.getModel() shouldBe "qwen2.5:0.5b"

    val withoutModel = OllamaConnectionDetails("http://localhost:49152")
    withoutModel.getBaseUrl() shouldBe "http://localhost:49152"
    withoutModel.getModel() shouldBe null
  }

  "OllamaContainerConnectionDetailsFactory" should "create OllamaConnectionDetails and extract an optional model" in {
    val factory = new OllamaContainerConnectionDetailsFactory()
    val details = factory.getConnectionDetails(sourceFor(() => null))
    details shouldBe a[OllamaConnectionDetails]

    final class WithModel { def getModel(): String = "qwen2.5:0.5b" }
    final class WithBlank { def getModel(): String = "   "          }
    final class Plain     {}

    OllamaContainerConnectionDetailsFactory.extractModel(new WithModel) shouldBe "qwen2.5:0.5b"
    OllamaContainerConnectionDetailsFactory.extractModel(new WithBlank) shouldBe null
    OllamaContainerConnectionDetailsFactory.extractModel(new Plain) shouldBe null
    OllamaContainerConnectionDetailsFactory.extractModel(null) shouldBe null
  }

  "ProviderSelection.resolve" should "configure Ollama from @ServiceConnection with no hand-written properties" in {
    val props = new Llm4sProperties
    val env   = new MockEnvironment
    val cd    = Some(OllamaConnectionDetails("http://localhost:49999", Some("qwen2.5:0.5b")))

    val resolved = ProviderSelection.resolve(props, env, cd)
    resolved.isSuccess shouldBe true
    val cfg = resolved.get().asInstanceOf[OllamaConfig]
    cfg.model shouldBe ModelName("qwen2.5:0.5b")
    cfg.baseUrl shouldBe BaseUrl("http://localhost:49999")
  }

  it should "prefer explicit llm4s.model over the container model" in {
    val props = new Llm4sProperties
    props.model = "llama3.2:1b"
    val env = new MockEnvironment
    val cd  = Some(OllamaConnectionDetails("http://localhost:49999", Some("qwen2.5:0.5b")))

    val cfg = ProviderSelection.resolve(props, env, cd).get().asInstanceOf[OllamaConfig]
    cfg.model shouldBe ModelName("llama3.2:1b")
    cfg.baseUrl shouldBe BaseUrl("http://localhost:49999")
  }

  it should "fail clearly when neither llm4s.model nor the container provides a model" in {
    val props = new Llm4sProperties
    val env   = new MockEnvironment
    val cd    = Some(OllamaConnectionDetails("http://localhost:49999", None))

    val resolved = ProviderSelection.resolve(props, env, cd)
    resolved.isFailure shouldBe true
    resolved.getError().getMessage should include("llm4s.model")
  }

  it should "validate context-window and reserve-completion with @ServiceConnection" in {
    val env = new MockEnvironment
    val cd  = Some(OllamaConnectionDetails("http://localhost:49999", Some("qwen2.5:0.5b")))

    Seq(0, -1).foreach { badWindow =>
      val props = new Llm4sProperties
      props.contextWindow = badWindow
      val resolved = ProviderSelection.resolve(props, env, cd)
      resolved.isFailure shouldBe true
      resolved.getError().getMessage should include("llm4s.context-window")
      resolved.getError().getMessage should include(badWindow.toString)
    }

    Seq(-1, 4096, 8192).foreach { badReserve =>
      val props = new Llm4sProperties
      props.contextWindow = 4096
      props.reserveCompletion = badReserve
      val resolved = ProviderSelection.resolve(props, env, cd)
      resolved.isFailure shouldBe true
      resolved.getError().getMessage should include("llm4s.reserve-completion")
      resolved.getError().getMessage should include(badReserve.toString)
    }

    val valid = new Llm4sProperties
    valid.contextWindow = 8192
    valid.reserveCompletion = 1024
    val cfg = ProviderSelection.resolve(valid, env, cd).get().asInstanceOf[OllamaConfig]
    cfg.contextWindow shouldBe 8192
    cfg.reserveCompletion shouldBe 1024
  }

  it should "override baseUrl when flat llm4s.provider is ollama" in {
    val props = new Llm4sProperties
    props.provider = "ollama"
    props.model = "qwen2.5:0.5b"
    props.baseUrl = "http://localhost:11434"
    val env = new MockEnvironment
    val cd  = Some(OllamaConnectionDetails("http://localhost:51234"))

    val cfg = ProviderSelection.resolve(props, env, cd).get().asInstanceOf[OllamaConfig]
    cfg.baseUrl shouldBe BaseUrl("http://localhost:51234")
  }

  it should "leave another flat provider untouched when @ServiceConnection is present" in {
    val props = new Llm4sProperties
    props.provider = "openai"
    props.model = "gpt-4o"
    props.apiKey = "sk-test"
    val env = new MockEnvironment
    val cd  = Some(OllamaConnectionDetails("http://localhost:51234", Some("qwen2.5:0.5b")))

    val cfg = ProviderSelection.resolve(props, env, cd).get()
    cfg shouldBe a[OpenAIConfig]
  }

  it should "override baseUrl for an ollama section under llm4s.providers.*" in {
    val props = new Llm4sProperties
    val env = new MockEnvironment()
      .withProperty("llm4s.default-provider", "local")
      .withProperty("llm4s.providers.local.provider", "ollama")
      .withProperty("llm4s.providers.local.model", "qwen2.5:0.5b")
      .withProperty("llm4s.providers.local.base-url", "http://localhost:11434")
    val cd = Some(OllamaConnectionDetails("http://localhost:54321"))

    val cfg = ProviderSelection.resolve(props, env, cd).get().asInstanceOf[OllamaConfig]
    cfg.model shouldBe ModelName("qwen2.5:0.5b")
    cfg.baseUrl shouldBe BaseUrl("http://localhost:54321")
  }

  it should "leave a non-ollama section under llm4s.providers.* untouched" in {
    val props = new Llm4sProperties
    val env = new MockEnvironment()
      .withProperty("llm4s.default-provider", "fx")
      .withProperty("llm4s.providers.fx.provider", "fixturechat")
      .withProperty("llm4s.providers.fx.model", "fixture-1")
      .withProperty("llm4s.providers.fx.api-key", "test-key")
    val cd = Some(OllamaConnectionDetails("http://localhost:54321"))

    val cfg = ProviderSelection.resolve(props, env, cd).get()
    cfg.providerId.asString shouldBe "fixturechat"
  }

  "Llm4sAutoConfiguration" should "create a JLlmClient bean from an OllamaConnectionDetails bean" in {
    new ApplicationContextRunner()
      .withConfiguration(AutoConfigurations.of(classOf[Llm4sAutoConfiguration]))
      .withBean(
        classOf[OllamaConnectionDetails],
        () => OllamaConnectionDetails("http://127.0.0.1:59999", Some("qwen2.5:0.5b"))
      )
      .run { ctx =>
        ctx.getStartupFailure shouldBe null
        ctx.containsBean("llm4sClient") shouldBe true
        ctx.getBean(classOf[JLlmClient]) should not be null
      }
  }
}
