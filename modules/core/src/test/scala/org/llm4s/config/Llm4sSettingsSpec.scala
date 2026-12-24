package org.llm4s.config

// scalafix:off DisableSyntax.NoConfigFactory
import com.sun.net.httpserver.HttpServer
import com.typesafe.config.{ Config, ConfigFactory }
// scalafix:on DisableSyntax.NoConfigFactory
import org.llm4s.types.ProviderModelTypes.{ ModelName, ProviderId, ProviderName }
import org.llm4s.types.Result
import org.llm4s.error.ConfigurationError
import org.llm4s.llmconnect.{ LLMClient, LLMConnect }
import org.llm4s.llmconnect.config.{ ContextLimits, ProviderConfig }
import org.llm4s.llmconnect.spi.{
  ProviderBuildContext,
  ProviderConfigContext,
  ProviderConfigSpec,
  ProviderDescriptor,
  ProviderRegistry
}
import org.llm4s.testutil.{ FixtureChatClient, FixtureChatConfig, FixtureChatProvider }
import org.llm4s.trace.TracingMode
import org.scalatest.EitherValues
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import pureconfig.ConfigObjectSource

import java.net.InetSocketAddress
import java.util.concurrent.{ CountDownLatch, Executors, TimeUnit }
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.{ Await, ExecutionContext, Future }
import scala.concurrent.duration.DurationInt

/** `Llm4sConfig.from`: llm4s settings read from a config the application supplies (#2340). */
class Llm4sSettingsSpec extends AnyWordSpec with Matchers with EitherValues:

  private def parse(hocon: String): Config = ConfigFactory.parseString(hocon)

  private def section(name: String, body: String, default: Boolean = true): String =
    val selected = if default then s"""llm4s.defaultProvider = "$name"\n""" else ""
    s"${selected}llm4s.providers.$name { $body }\n"

  private def settings(hocon: String): Llm4sSettings = Llm4sConfig.from(parse(hocon)).value

  private def fixture(config: ProviderConfig): FixtureChatConfig = config match
    case f: FixtureChatConfig => f
    case other                => fail(s"Expected FixtureChatConfig, got $other")

  private def withSystemProperty[A](key: String, value: String)(body: => A): A =
    val original = System.getProperty(key)
    // scalafix:off DisableSyntax.NoConfigFactory
    try
      System.setProperty(key, value)
      ConfigFactory.invalidateCaches()
      body
    finally
      if original == null then System.clearProperty(key) else System.setProperty(key, original)
      ConfigFactory.invalidateCaches()
    // scalafix:on DisableSyntax.NoConfigFactory

  private def windowOf(settings: Llm4sSettings): Option[Int] =
    settings.modelRegistryService().value.lookup(ModelName("probe-model")).value.maxInputTokens

  /**
   * Runs `body` with the URL of a model registry whose `probe-model` has a context window of 1000 on the first request,
   * 2000 on the second and so on, and with the count of requests so far. A request number in `failing` gets a 500.
   */
  private def withChangingRegistry[A](failing: Set[Int] = Set.empty, together: Int = 1)(
    body: (String, AtomicInteger) => A
  ): A =
    val requests = AtomicInteger(0)
    val arrived  = CountDownLatch(together)
    val pool     = Executors.newFixedThreadPool(4)
    val server   = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.setExecutor(pool)
    server.createContext(
      "/",
      exchange => {
        val n = requests.incrementAndGet()
        arrived.countDown()
        arrived.await(10, TimeUnit.SECONDS)
        val reply =
          s"""{"probe-model":{"litellm_provider":"fixturechat","mode":"chat","max_input_tokens":${n * 1000}}}"""
        val bytes = reply.getBytes("UTF-8")
        exchange.sendResponseHeaders(if failing.contains(n) then 500 else 200, bytes.length.toLong)
        exchange.getResponseBody.write(bytes)
        exchange.close()
      }
    )
    server.start()
    try body(s"http://127.0.0.1:${server.getAddress.getPort}/models.json", requests)
    finally
      server.stop(0)
      pool.shutdownNow()

  /** [[FixtureChatProvider]], with the context window the model registry gives, as the real providers resolve it. */
  private object RegistryWindowProvider extends ProviderDescriptor:
    val id: ProviderId                 = FixtureChatProvider.id
    val configSpec: ProviderConfigSpec = FixtureChatProvider.configSpec
    def buildConfig(section: NamedProviderConfig, context: ProviderConfigContext): Result[ProviderConfig] =
      FixtureChatProvider.buildConfig(section, context).map { config =>
        val limits = context.contextWindows.resolve(Seq(id), section.model, 1, 1, _ => ContextLimits(1, 1))
        fixture(config).copy(contextWindow = limits.contextWindow)
      }
    def build(config: ProviderConfig, context: ProviderBuildContext): Result[LLMClient] =
      FixtureChatProvider.build(config, context)

  private def registryUrl(url: String): String = s"""llm4s.modelRegistry.url = "$url"\n"""

  "The model registry of one Llm4sSettings" should {

    given ProviderRegistry = ProviderRegistry.of(RegistryWindowProvider)

    val main = section("main", """provider = "fixturechat", model = "probe-model", apiKey = "k"""")

    "be loaded once for the registry and every provider config, so they agree" in withChangingRegistry() {
      (url, requests) =>
        val s = settings(registryUrl(url) + main)

        s.defaultProvider().value.contextWindow shouldBe 1000
        windowOf(s) shouldBe Some(1000)
        s.provider(ProviderName("main")).value.contextWindow shouldBe 1000
        s.providerConfigs().value(ProviderName("main")).value.contextWindow shouldBe 1000
        requests.get shouldBe 1
    }

    "be loaded again by new settings, for the registry and the provider config together" in withChangingRegistry() {
      (url, _) =>
        windowOf(settings(registryUrl(url) + main)) shouldBe Some(1000)

        val fresh = settings(registryUrl(url) + main)
        windowOf(fresh) shouldBe Some(2000)
        fresh.defaultProvider().value.contextWindow shouldBe 2000
    }

    "be loaded again when the configuration names another source" in withChangingRegistry() { (url, _) =>
      var current = parse(registryUrl(url))
      val s       = Llm4sConfig.of(ConfigObjectSource(Right(current)))
      windowOf(s) shouldBe Some(1000)

      current = parse(registryUrl(s"$url?other"))
      windowOf(s) shouldBe Some(2000)
    }

    "be loaded again after a load that failed" in withChangingRegistry(failing = Set(1)) { (url, requests) =>
      val s = settings(registryUrl(url))

      s.modelRegistryService().left.value shouldBe a[ConfigurationError]
      windowOf(s) shouldBe Some(2000)
      windowOf(s) shouldBe Some(2000)
      requests.get shouldBe 2
    }

    "be the same for callers whose first loads overlap" in withChangingRegistry(together = 2) { (url, _) =>
      val s    = settings(registryUrl(url))
      val pool = Executors.newFixedThreadPool(2)
      try
        given ExecutionContext = ExecutionContext.fromExecutor(pool)
        val both               = Future.sequence(List.fill(2)(Future(s.modelRegistryService().value)))
        val registries         = Await.result(both, 30.seconds)
        (registries.head should be).theSameInstanceAs(registries(1))
        (s.modelRegistryService().value should be).theSameInstanceAs(registries.head)
      finally pool.shutdownNow()
    }

    "be shared by the calls on Llm4sConfig" in {
      (Llm4sConfig.modelRegistryService().value should be).theSameInstanceAs(Llm4sConfig.modelRegistryService().value)
    }
  }

  "Llm4sConfig.from" should {

    "read the default provider from the given config, not application.conf" in {
      val cfg = settings(section("tenant-a", """provider = "fixturechat", model = "model-a", apiKey = "key-a""""))
        .defaultProvider()
        .value
      fixture(cfg).model.asString shouldBe "model-a"
      fixture(cfg).apiKey shouldBe "key-a"
    }

    "keep two configs in one JVM independent, down to the clients they build" in {
      val a = settings(section("tenant", """provider = "fixturechat", model = "model-a", apiKey = "key-a""""))
      val b = settings(section("tenant", """provider = "fixturechat", model = "model-b", apiKey = "key-b""""))

      val clients = for
        registryA <- a.modelRegistryService()
        cfgA      <- a.defaultProvider()
        clientA   <- LLMConnect.getClient(cfgA)(using registryA)
        registryB <- b.modelRegistryService()
        cfgB      <- b.defaultProvider()
        clientB   <- LLMConnect.getClient(cfgB)(using registryB)
      yield (clientA, clientB)

      clients.value match
        case (ca: FixtureChatClient, cb: FixtureChatClient) =>
          ca.config.model.asString shouldBe "model-a"
          ca.config.apiKey shouldBe "key-a"
          cb.config.model.asString shouldBe "model-b"
          cb.config.apiKey shouldBe "key-b"
        case other => fail(s"Expected two FixtureChatClients, got $other")

      // The process-wide default is untouched by either.
      fixture(Llm4sConfig.defaultProvider().value).model.asString shouldBe "fixture-model"
    }

    "resolve a named section and list the sections" in {
      // Another spec may leave a cached -Dllm4s.providers.* property behind; system properties
      // override the given config, so start from the current (restored) set.
      // scalafix:off DisableSyntax.NoConfigFactory
      ConfigFactory.invalidateCaches()
      // scalafix:on DisableSyntax.NoConfigFactory
      val s = settings(
        section("main", """provider = "fixturechat", model = "m1", apiKey = "k1"""") +
          section("other", """provider = "fixturechat", model = "m2", apiKey = "k2"""", default = false)
      )
      fixture(s.provider(ProviderName("other")).value).model.asString shouldBe "m2"
      s.defaultProviderName().value shouldBe ProviderName("main")
      s.providers().value.namedProviders.keySet shouldBe Set(ProviderName("main"), ProviderName("other"))
      val sections = s.providerConfigs().value
      sections.keySet shouldBe Set(ProviderName("main"), ProviderName("other"))
      sections.values.forall(_.isRight) shouldBe true
    }

    "fall back to the vendor's shared llm4s.credentials key, as the default source does" in {
      val s = settings(
        """llm4s.credentials.fixturechat.apiKey = "shared-key"
          |""".stripMargin + section("main", """provider = "fixturechat", model = "m"""")
      )
      fixture(s.defaultProvider().value).apiKey shouldBe "shared-key"
      s.apiKeySources().value(ProviderName("main")) shouldBe a[ApiKeySource.Credentials]
    }

    "let JVM system properties override the given config, as they override application.conf" in {
      withSystemProperty("llm4s.providers.main.apiKey", "from-system-property") {
        val cfg = settings(section("main", """provider = "fixturechat", model = "m", apiKey = "from-config""""))
          .defaultProvider()
          .value
        fixture(cfg).apiKey shouldBe "from-system-property"
      }
    }

    "keep every module's reference.conf beneath the given config" in {
      val s = settings("")
      s.tracing().value.mode shouldBe TracingMode.Console
      s.modelRegistryConfig().value shouldBe org.llm4s.model.ModelRegistryConfig.default
      s.httpNetwork().isRight shouldBe true
      s.exchangeLogging().isRight shouldBe true
    }

    "read one model registry source, and refuse two" in {
      settings("""llm4s.modelRegistry.filePath = "/tmp/models.json"""").modelRegistryConfig().value.source shouldBe
        org.llm4s.model.ModelRegistrySource.File("/tmp/models.json")
      settings(
        """llm4s.modelRegistry { filePath = "/tmp/models.json", url = "https://example.invalid/m.json" }"""
      ).modelRegistryConfig().isLeft shouldBe true
    }

    "read the tracing block of the given config" in {
      settings("""llm4s.tracing.mode = "noop"""").tracing().value.mode shouldBe TracingMode.NoOp
    }

    "read the embeddings block of the given config" in {
      val s = settings(
        """llm4s.embeddings {
          |  model = "fixtureembedding/fixture-embed-small"
          |  fixtureembedding { apiKey = "emb-key" }
          |}
          |""".stripMargin
      )
      val cfg = s.embeddings().value
      cfg.providerId.asString shouldBe "fixtureembedding"
      cfg.model.asString shouldBe "fixture-embed-small"
      s.textEmbeddingModel().value.name shouldBe ModelName("fixture-embed-small")
    }

    "report a section that is not there as Llm4sConfig does" in {
      val s = settings(section("main", """provider = "fixturechat", model = "m", apiKey = "k""""))
      s.provider(ProviderName("missing")).isLeft shouldBe true
      s.listModels(ProviderName("missing")).isLeft shouldBe true
    }

    "fail with a ConfigurationError, not an exception, when the config cannot be resolved" in {
      val result = Llm4sConfig.from(parse("llm4s.providers.main.model = ${LLM4S_2340_SURELY_UNSET_VARIABLE}"))
      result.left.value shouldBe a[ConfigurationError]
    }

    "never quote a resolved value, such as a credential, in the error for a config that cannot be resolved" in {
      val result = Llm4sConfig.from(
        parse("""secret = "sk-settings-secret-1"
                |llm4s.providers.main.apiKey = ${secret} []""".stripMargin)
      )
      val error = result.left.value
      error shouldBe a[ConfigurationError]
      error.message should startWith("Cannot resolve the given configuration")
      (error.message should not).include("sk-settings-secret-1")
      (error.formatted should not).include("sk-settings-secret-1")
    }

    "report a modelRegistry key that is not a string, instead of quietly using the bundled registry (#2804)" in {
      settings("llm4s.modelRegistry.filePath = [1, 2]").modelRegistryConfig().left.value shouldBe a[ConfigurationError]
      settings("llm4s.modelRegistry.url = { a = 1 }").modelRegistryService().left.value shouldBe a[ConfigurationError]
      settings("""llm4s.modelRegistry.filePath = " /tmp/models.json " """).modelRegistryConfig().value.source shouldBe
        org.llm4s.model.ModelRegistrySource.File("/tmp/models.json")
    }

    "route a section built in code by llm4s.http, as it routes a configured one (#2804)" in {
      import org.llm4s.types.ProviderModelTypes.{ ApiKey, ModelName, ProviderId }
      val section = NamedProviderConfig(ProviderId("fixturechat"), ModelName("m"), None, Some(ApiKey("k")))
      val built = settings("""llm4s.http.proxy.url = "http://proxy.corp:3128" """)
        .providerFromSection(ProviderName("built"), section)
        .value
      built.network.proxy.map(_.host) shouldBe Some("proxy.corp")
      // and the process-wide configuration, which is what llm4s-repl reads
      withSystemProperty("llm4s.http.proxy.url", "http://proxy.corp:3128") {
        Llm4sConfig.providerFromSection(ProviderName("built"), section).value.network.proxy.map(_.host)
      } shouldBe Some("proxy.corp")
    }

    "honour an explicit ProviderRegistry" in {
      val s = settings(section("main", """provider = "fixturechat", model = "m", apiKey = "k""""))
      s.defaultProvider()(using ProviderRegistry.of()).isLeft shouldBe true
    }
  }
