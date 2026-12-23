package org.llm4s.llmconnect.provider

import org.llm4s.types.ProviderModelTypes.BaseUrl
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.config.NamedProviderConfig
import org.llm4s.error.ConfigurationError
import org.llm4s.llmconnect.config.{ AnthropicConfig, AnthropicWorkloadIdentity, ContextWindowResolver }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.{ CompletionOptions, Conversation, StreamedChunk, UserMessage }
import org.llm4s.llmconnect.spi.ProviderRegistry
import org.llm4s.security.{ KnownSecrets, Secret }
import org.llm4s.testkit.{ FakeTokenExchangeServer, ProviderModuleChecks, ProviderTestConfig, TestJwt }
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.nio.file.{ Files, Path }

class AnthropicWorkloadIdentitySpec extends AnyWordSpec with Matchers with EitherValues with ProviderModuleChecks:

  private given ProviderRegistry = ProviderRegistry.default

  private def sectionResult(body: String): Result[NamedProviderConfig] =
    ProviderTestConfig.loadSection("main", s"llm4s.providers.main {\n$body\n}")

  private def sectionOf(body: String): NamedProviderConfig =
    sectionResult(body).fold(error => fail(error.message), identity)

  private val conversation = Conversation(Seq(UserMessage("hi")))

  /** A stream sent with the exchanged token succeeds and delivers at least one chunk. */
  private def assertStreamsWithToken(client: LLMClient): Unit =
    val chunks = scala.collection.mutable.ListBuffer.empty[StreamedChunk]
    client.streamComplete(conversation, CompletionOptions())(chunks += _).isRight shouldBe true
    chunks should not be empty

  // A Windows path has backslashes, which a quoted HOCON string reads as escapes (`\U` is not one).
  private def hoconEscaped(value: String): String = value.replace("\\", "\\\\")

  private def section(baseUrl: String, svid: String, idTokenKey: String = "identityTokenFile") =
    s"""provider = "anthropic"
       |model = "claude-test"
       |baseUrl = "$baseUrl"
       |auth { $idTokenKey = "${hoconEscaped(
        svid
      )}", federationRuleId = "fdrl_1", organizationId = "org_1", workspaceId = "wrkspc_1" }""".stripMargin

  // On POSIX the name gets a backslash, as every Windows path has, so the HOCON escaping is exercised everywhere.
  private val svidPrefix = if java.io.File.separatorChar == '/' then "svid\\Ufile" else "svid"

  private def svidFile(jwt: String) =
    val file = Files.createTempFile(svidPrefix, ".jwt")
    file.toFile.deleteOnExit()
    Files.writeString(file, jwt)

  "an anthropic section with auth" should {
    "exchange the SVID with the jwt-bearer grant and call messages with the access token" in FakeTokenExchangeServer
      .withServer { fake =>
        val jwt    = TestJwt.es256("spiffe://llm4s.test/app", "https://api.anthropic.com")
        val file   = svidFile(jwt)
        val client = assertBuildsClient(AnthropicProvider, sectionOf(section(fake.baseUrl, file.toString)))
        client.complete(conversation, CompletionOptions()).isRight shouldBe true
        val grant = fake.exchanges.head
        grant("grant_type") shouldBe "urn:ietf:params:oauth:grant-type:jwt-bearer"
        grant("assertion") shouldBe jwt
        grant("federation_rule_id") shouldBe "fdrl_1"
        grant("organization_id") shouldBe "org_1"
        fake.apiAuthorizations.last shouldBe "Bearer t1"
      }

    "mask the access token the SDK obtained when the API's error body echoes it bare (#1932)" in KnownSecrets.isolated {
      val token  = "opaqueAnthropicAccess01"
      val seen   = new java.util.concurrent.ConcurrentLinkedQueue[String]()
      val server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("localhost", 0), 0)
      def reply(ex: com.sun.net.httpserver.HttpExchange, status: Int, body: String): Unit =
        ex.getRequestBody.readAllBytes()
        val bytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8)
        ex.getResponseHeaders.add("Content-Type", "application/json")
        ex.sendResponseHeaders(status, bytes.length.toLong)
        ex.getResponseBody.write(bytes)
        ex.close()
      server.createContext(
        "/v1/oauth/token",
        ex => reply(ex, 200, s"""{"access_token":"$token","token_type":"Bearer","expires_in":3600}""")
      )
      server.createContext(
        "/v1/messages",
        ex =>
          seen.add(Option(ex.getRequestHeaders.getFirst("Authorization")).getOrElse(""))
          reply(
            ex,
            403,
            s"""{"type":"error","error":{"type":"permission_error","message":"request with $token is denied"}}"""
          )
      )
      server.start()
      val outcome = scala.util.Try {
        val file    = svidFile(TestJwt.es256("spiffe://llm4s.test/app", "https://api.anthropic.com"))
        val base    = s"http://localhost:${server.getAddress.getPort}"
        val client  = assertBuildsClient(AnthropicProvider, sectionOf(section(base, file.toString)))
        val message = client.complete(conversation, CompletionOptions()).left.value.message
        client.close()
        message
      }
      server.stop(0)
      val message = outcome.get
      seen.toArray.toSeq should contain(s"Bearer $token")
      message should include("denied")
      (message should not).include(token)
    }

    "refresh after a 401" in FakeTokenExchangeServer.withServer { fake =>
      val file   = svidFile(TestJwt.es256("spiffe://llm4s.test/app", "https://api.anthropic.com"))
      val client = assertBuildsClient(AnthropicProvider, sectionOf(section(fake.baseUrl, file.toString)))
      client.complete(conversation, CompletionOptions()).isRight shouldBe true
      fake.rejectNextApiCalls(1)
      val second = client.complete(conversation, CompletionOptions())
      info(
        s"second call after a forced 401: ${second.fold(_.toString.take(120), _ => "Right")}; tokens issued: ${fake.issuedTokens}; authorizations: ${fake.apiAuthorizations}"
      )
      second.isRight shouldBe true
      fake.issuedTokens.size should be >= 2
    }

    "exchange the SVID and stream messages with the access token" in FakeTokenExchangeServer.withServer { fake =>
      val file   = svidFile(TestJwt.es256("spiffe://llm4s.test/app", "https://api.anthropic.com"))
      val client = assertBuildsClient(AnthropicProvider, sectionOf(section(fake.baseUrl, file.toString)))
      assertStreamsWithToken(client)
      fake.exchanges should have size 1
      fake.apiAuthorizations shouldBe Seq("Bearer t1")
    }

    "refresh after a 401 while streaming" in FakeTokenExchangeServer.withServer { fake =>
      val file   = svidFile(TestJwt.es256("spiffe://llm4s.test/app", "https://api.anthropic.com"))
      val client = assertBuildsClient(AnthropicProvider, sectionOf(section(fake.baseUrl, file.toString)))
      assertStreamsWithToken(client)
      fake.rejectNextApiCalls(1)
      assertStreamsWithToken(client)
      fake.issuedTokens.size should be >= 2
      fake.apiAuthorizations.last shouldBe s"Bearer ${fake.issuedTokens.last}"
    }

    "exchange again once the token has expired" in FakeTokenExchangeServer.withServer { fake =>
      fake.setExpiresIn(0)
      val file   = svidFile(TestJwt.es256("spiffe://llm4s.test/app", "https://api.anthropic.com"))
      val client = assertBuildsClient(AnthropicProvider, sectionOf(section(fake.baseUrl, file.toString)))
      client.complete(conversation, CompletionOptions()).isRight shouldBe true
      client.complete(conversation, CompletionOptions()).isRight shouldBe true
      fake.issuedTokens.size should be >= 2
      fake.apiAuthorizations.last shouldBe s"Bearer ${fake.issuedTokens.last}"
    }

    "present the rotated SVID on the next exchange" in FakeTokenExchangeServer.withServer { fake =>
      fake.setExpiresIn(0)
      val first  = TestJwt.es256("spiffe://llm4s.test/app", "https://api.anthropic.com")
      val file   = svidFile(first)
      val client = assertBuildsClient(AnthropicProvider, sectionOf(section(fake.baseUrl, file.toString)))
      client.complete(conversation, CompletionOptions()).isRight shouldBe true
      val second = TestJwt.es256("spiffe://llm4s.test/app", "https://api.anthropic.com")
      Files.writeString(file, second)
      client.complete(conversation, CompletionOptions()).isRight shouldBe true
      fake.exchanges.map(_("assertion")).distinct shouldBe Seq(first, second)
    }

    "make one exchange for concurrent calls" in FakeTokenExchangeServer.withServer { fake =>
      import scala.jdk.CollectionConverters.*
      val file   = svidFile(TestJwt.es256("spiffe://llm4s.test/app", "https://api.anthropic.com"))
      val client = assertBuildsClient(AnthropicProvider, sectionOf(section(fake.baseUrl, file.toString)))
      val pool   = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()
      val calls = (1 to 10).map(_ =>
        (
          () => client.complete(conversation, CompletionOptions()).fold(_.toString, _ => "ok")
        ): java.util.concurrent.Callable[String]
      )
      try pool.invokeAll(calls.asJava).asScala.map(_.get()).toList shouldBe List.fill(10)("ok")
      finally pool.shutdown()
      fake.issuedTokens shouldBe Seq("t1")
      fake.apiAuthorizations shouldBe Seq.fill(10)("Bearer t1")
    }

    // `refusedBaseUrl` reaches the fake, where the SDK would post the jwt-bearer grant, so a refusal that came
    // after any request would show in its records.
    "be refused on every entry point, before the SDK posts the grant, for a baseUrl the rules refuse" in
      FakeTokenExchangeServer.withServer { fake =>
        given org.llm4s.model.ModelRegistryService = org.llm4s.model.ModelRegistryTestSupport.defaultService()
        val file = svidFile(TestJwt.es256("spiffe://llm4s.test/app", "https://api.anthropic.com"))
        val body = section(fake.refusedBaseUrl, file.toString)
        // Section validation leaves the baseUrl to the provider, so the section itself loads.
        val named = sectionOf(body)
        // Chat from a section: buildConfig, as Llm4sConfig.provider, LLMConnect and the testkit use.
        ProviderModuleChecks.buildClient(AnthropicProvider, named).left.value shouldBe a[ConfigurationError]
        ProviderTestConfig.loadProvider("main", s"llm4s.providers.main {\n$body\n}").left.value shouldBe
          a[ConfigurationError]
        // Chat from a config built by hand: the companion apply, LLMConnect and the constructor.
        val byHand = AnthropicConfig(
          Secret(""),
          ModelName("claude-test"),
          BaseUrl(fake.refusedBaseUrl),
          200000,
          4096,
          Some(AnthropicWorkloadIdentity(file, "fdrl_1", "org_1"))
        )
        AnthropicClient(byHand).left.value shouldBe a[ConfigurationError]
        org.llm4s.llmconnect.LLMConnect.getClient(byHand).left.value shouldBe a[ConfigurationError]
        an[IllegalArgumentException] should be thrownBy new AnthropicClient(byHand)
        // Model listing refuses workload identity outright.
        org.llm4s.config.AnthropicModelLister
          .listModels(named, org.llm4s.http.Llm4sHttpClient.create())
          .left
          .value shouldBe a[ConfigurationError]
        fake.exchanges shouldBe empty
        fake.apiAuthorizations shouldBe empty
      }

    "reject a SPIFFE socket source and suggest the file option" in {
      val body   = section("https://api.anthropic.com", "anthropic", "identityTokenAudience")
      val result = ProviderTestConfig.loadProvider("main", s"llm4s.providers.main {\n$body\n}")
      result.left.value.message should include("SPIFFE socket")
      result.left.value.message should include("identityTokenFile")
    }

    "reject a literal identityToken, since the SDK reads only a file" in {
      val body   = section("https://api.anthropic.com", "eyJ.x.y", "identityToken")
      val result = ProviderTestConfig.loadProvider("main", s"llm4s.providers.main {\n$body\n}")
      result.left.value.message should include("identityTokenFile")
    }

    "refuse a plain-http baseUrl, since the SDK posts the identity token there" in {
      val body   = section("http://api.example", "/s")
      val result = ProviderTestConfig.loadProvider("main", s"llm4s.providers.main {\n$body\n}")
      result.left.value shouldBe a[ConfigurationError]
      result.left.value.message should (include("llm4s.providers.main.baseUrl").and(include("https")))
    }

    "accept an https baseUrl, and plain http only to a loopback host" in {
      for url <- Seq("https://api.anthropic.com", "http://127.0.0.1:9", "http://localhost:9") do
        val body = section(url, "/s")
        ProviderTestConfig.loadProvider("main", s"llm4s.providers.main {\n$body\n}").isRight shouldBe true
    }

    "keep the federation ids out of toString" in {
      val body   = section("https://api.anthropic.com", "/s")
      val config = ProviderTestConfig.loadProvider("main", s"llm4s.providers.main {\n$body\n}").value
      config.toString should include("workloadIdentity=Some(AnthropicWorkloadIdentity(")
      for id <- Seq("fdrl_1", "org_1", "wrkspc_1") do (config.toString should not).include(id)
    }

    "refuse to list models, naming the reason, rather than fail for a missing apiKey" in {
      val error = org.llm4s.config.AnthropicModelLister
        .listModels(sectionOf(section("https://api.anthropic.com", "/s")), org.llm4s.http.Llm4sHttpClient.create())
        .left
        .value
      error shouldBe a[ConfigurationError]
      error.message should include("model listing is not supported with workload identity auth for anthropic")
    }

    "reject a blank federationRuleId or organizationId, naming the auth key" in {
      val valid = section("https://api.anthropic.com", "/s")
      for (key, value) <- Seq("federationRuleId" -> "fdrl_1", "organizationId" -> "org_1") do
        val blanked = valid.replace(s"""$key = "$value"""", s"""$key = " """")
        blanked should not be valid
        sectionResult(blanked).left.value.message should include(s"auth.$key")
    }

    "reject a missing federationRuleId" in {
      sectionResult(
        section("https://api.anthropic.com", "/s").replace("federationRuleId = \"fdrl_1\", ", "")
      ).isLeft shouldBe true
    }
  }

  "an AnthropicConfig with workload identity built without a named section" should {
    given org.llm4s.model.ModelRegistryService = org.llm4s.model.ModelRegistryTestSupport.defaultService()
    given ContextWindowResolver                = ContextWindowResolver(summon[org.llm4s.model.ModelRegistryService])

    val identity = AnthropicWorkloadIdentity(Path.of("/var/run/svid.jwt"), "fdrl_1", "org_1")

    def fromValues(baseUrl: String, apiKey: String = "") =
      AnthropicConfig.fromValues(ModelName("claude-test"), Secret(apiKey), BaseUrl(baseUrl), Some(identity))

    "keep the workload identity and the timeouts independently" in {
      import scala.concurrent.duration.DurationInt
      val timeouts = org.llm4s.llmconnect.config.ProviderTimeouts(Some(45.seconds), Some(5.minutes))
      val config   = fromValues("https://api.anthropic.com").value.withTimeouts(timeouts)
      config.timeouts shouldBe timeouts
      config.workloadIdentity shouldBe Some(identity)
      config.withWorkloadIdentity(None).timeouts shouldBe timeouts
      AnthropicConfig.validate(config).isRight shouldBe true
    }

    "be refused by fromValues with a plain-http baseUrl to a non-loopback host" in {
      val error = fromValues("http://api.example").left.value
      error shouldBe a[ConfigurationError]
      error.message should (include("baseUrl").and(include("https")))
    }

    "be accepted by fromValues over https, and over plain http only to a loopback host" in {
      for url <- Seq("https://api.anthropic.com", "http://127.0.0.1:9", "http://localhost:9") do
        fromValues(url).isRight shouldBe true
    }

    "be refused by fromValues for an https baseUrl that is not api.anthropic.com" in {
      for url <- Seq(
          "https://gateway.example",
          "https://api.anthropic.com.evil.example",
          "https://evilapi.anthropic.com",
          "https://anthropic.com",
          "https://api.anthropic.com.",
          "https://u:pw@api.anthropic.com",
          "https://api.anthropic.com@gateway.example"
        )
      do
        withClue(url) {
          val error = fromValues(url).left.value
          error shouldBe a[ConfigurationError]
          error.message should (include("baseUrl").and(include("api.anthropic.com")))
        }
      fromValues("HTTPS://API.ANTHROPIC.COM").isRight shouldBe true
    }

    "be refused by fromValues with an apiKey as well" in {
      fromValues("https://api.anthropic.com", apiKey = "sk-ant").left.value shouldBe a[ConfigurationError]
    }

    "leave a plain-http baseUrl alone without workload identity" in {
      AnthropicConfig
        .fromValues(ModelName("claude-test"), Secret("sk-ant"), BaseUrl("http://api.example"))
        .isRight shouldBe true
    }

    "be refused by AnthropicClient when built with apply or changed with a with* setter" in {
      val valid = fromValues("https://api.anthropic.com").value
      val bad = Seq(
        valid.withBaseUrl(BaseUrl("http://api.example")),
        valid.withBaseUrl(BaseUrl("https://gateway.example")),
        valid.withApiKey(Secret("sk-ant")),
        AnthropicConfig(
          Secret(""),
          ModelName("claude-test"),
          BaseUrl("http://localhost@api.example"),
          200000,
          4096,
          Some(identity)
        )
      )
      for config <- bad do
        AnthropicClient(config).left.value shouldBe a[ConfigurationError]
        an[IllegalArgumentException] should be thrownBy new AnthropicClient(config)
      AnthropicClient(valid).value.close()
    }

    "be refused by fromValues, AnthropicClient and the with* setters for a blank required id or optional id" in {
      val blanks = Seq(
        "workloadIdentity.federationRuleId"  -> identity.withFederationRuleId(" "),
        "workloadIdentity.organizationId"    -> identity.withOrganizationId(""),
        "workloadIdentity.serviceAccountId"  -> identity.withServiceAccountId(" "),
        "workloadIdentity.workspaceId"       -> identity.withWorkspaceId(""),
        "workloadIdentity.identityTokenFile" -> identity.withIdentityTokenFile(Path.of(""))
      )
      for (field, blank) <- blanks do
        withClue(field) {
          val error =
            AnthropicConfig
              .fromValues(ModelName("claude-test"), Secret(""), BaseUrl("https://api.anthropic.com"), Some(blank))
              .left
              .value
          error shouldBe a[ConfigurationError]
          error.asInstanceOf[ConfigurationError].missingKeys shouldBe List(field)
          error.message should include(field)
          val built = fromValues("https://api.anthropic.com").value.withWorkloadIdentity(Some(blank))
          AnthropicClient(built).left.value shouldBe a[ConfigurationError]
          an[IllegalArgumentException] should be thrownBy new AnthropicClient(built)
        }
    }

    "leave AnthropicClient refusing a blank apiKey once the identity is removed, rather than send no credential" in {
      val keyless = fromValues("https://api.anthropic.com").value.withWorkloadIdentity(None)
      for key <- Seq("", "  ") do
        val error = AnthropicClient(keyless.withApiKey(Secret(key))).left.value
        error shouldBe a[ConfigurationError]
        error.message should include("apiKey")
        an[IllegalArgumentException] should be thrownBy new AnthropicClient(keyless.withApiKey(Secret(key)))
    }

    "apply the same rules to the Java and Kotlin path: the short apply and withWorkloadIdentity" in {
      // the short apply with a blank key and no identity would authenticate as nobody
      for key <- Seq("", "  ") do
        AnthropicClient(AnthropicConfig(Secret(key), ModelName("claude-test"))).left.value.message should include(
          "apiKey"
        )
      // the short apply's default base URL is api.anthropic.com, so a keyless config with an identity is valid
      val federated = AnthropicConfig(Secret(""), ModelName("claude-test")).withWorkloadIdentity(identity)
      AnthropicConfig.validate(federated) shouldBe Right(federated)
      val bad = Seq(
        AnthropicConfig(Secret("sk-ant"), ModelName("claude-test")).withWorkloadIdentity(identity),
        AnthropicConfig(Secret("sk-ant"), ModelName("claude-test")).withWorkloadIdentity(Some(identity)),
        federated.withApiKey(Secret("sk-ant")),
        federated.withBaseUrl(BaseUrl("https://gateway.example")),
        federated.withWorkloadIdentity(identity.withOrganizationId("")),
        federated.withWorkloadIdentity(None)
      )
      for config <- bad do AnthropicClient(config).left.value shouldBe a[ConfigurationError]
    }
  }

  "AnthropicClient with workload identity" should {
    given org.llm4s.model.ModelRegistryService = org.llm4s.model.ModelRegistryTestSupport.defaultService()

    def configFor(file: Path) =
      AnthropicConfig(Secret(""), ModelName("claude-test")).withWorkloadIdentity(
        AnthropicWorkloadIdentity(file, "fdrl_1", "org_1")
      )

    "refuse an identity token file the SDK would read unchecked: a directory or a file larger than a token (#1818)" in {
      val dir = Files.createTempDirectory("svid-dir")
      dir.toFile.deleteOnExit()
      val big = Files.createTempFile("svid-big", ".jwt")
      big.toFile.deleteOnExit()
      Files.write(big, Array.fill[Byte](64 * 1024 + 1)('a'.toByte))
      for (path, reason) <- Seq(dir -> "not a regular file", big -> "larger than 65536 bytes") do
        withClue(path) {
          val error = AnthropicClient(configFor(path)).left.value
          error shouldBe a[ConfigurationError]
          error.message should (include("workloadIdentity.identityTokenFile").and(include(reason)))
          error.asInstanceOf[ConfigurationError].missingKeys shouldBe List("workloadIdentity.identityTokenFile")
          AnthropicClient(
            configFor(path),
            org.llm4s.llmconnect.LlmClientOptions(metrics = org.llm4s.metrics.MetricsCollector.noop)
          ).left.value shouldBe a[ConfigurationError]
          an[IllegalArgumentException] should be thrownBy new AnthropicClient(configFor(path))
        }
    }

    "accept a regular token file, and a path not written yet, which an identity agent may create later (#1818)" in {
      val file = svidFile("eyJ.svid.sig")
      AnthropicClient(configFor(file)).value.close()
      val missing = file.resolveSibling(s"not-yet-${System.nanoTime()}.jwt")
      AnthropicClient(configFor(missing)).value.close()
      AnthropicClient(AnthropicConfig(Secret("sk-ant"), ModelName("claude-test"))).value.close()
    }

    "carry a Stable AnthropicWorkloadIdentity (#1818)" in {
      val cls = classOf[AnthropicWorkloadIdentity]
      cls.isAnnotationPresent(classOf[org.llm4s.annotation.Stable]) shouldBe true
      cls.isAnnotationPresent(classOf[org.llm4s.annotation.Experimental]) shouldBe false
    }
  }

  "AnthropicClient.mapError" should {
    val echoed = Seq("fdrl_secret_1", "org_secret_1", "svac_secret_1", "wrkspc_secret_1", "opaque-access-tok-1")
    val body =
      """{"error":"federation rejected","federation_rule_id":"fdrl_secret_1","organization_id":"org_secret_1",""" +
        """"service_account_id":"svac_secret_1","workspace_id":"wrkspc_secret_1","access_token":"opaque-access-tok-1"}"""

    "redact the federation exchange's reply and the registered ids from any SDK failure" in KnownSecrets.isolated {
      Seq("fdrl_secret_1", "org_secret_1", "svac_secret_1", "wrkspc_secret_1").foreach(KnownSecrets.registerIdentifier)
      val failures = Seq(
        new com.anthropic.errors.AnthropicInvalidDataException(s"invalid token response: $body"),
        new IllegalStateException(s"token exchange failed: $body")
      )
      for failure <- failures do
        val error = AnthropicClient.mapError(failure)
        error.message should include("federation rejected")
        for secret <- echoed do (error.message should not).include(secret)
    }

    "redact an API key echoed by a failure when it is registered" in KnownSecrets.isolated {
      Secret("opaque-anthropic-key-1")
      val error = AnthropicClient.mapError(new IllegalStateException("rejected key opaque-anthropic-key-1"))
      (error.message should not).include("opaque-anthropic-key-1")
    }
  }
