package org.llm4s.config

// scalafix:off DisableSyntax.NoConfigFactory
import com.typesafe.config.{ Config, ConfigFactory, ConfigResolveOptions }
// scalafix:on DisableSyntax.NoConfigFactory
import org.llm4s.error.ConfigurationError
import org.llm4s.mcp.{
  MCPHttpOptions,
  MCPServerConfig,
  SSETransport,
  StdioTransport,
  StreamableHTTPTransport,
  ToolChangePolicy
}
import org.llm4s.types.ProviderModelTypes.asKey
import org.scalatest.EitherValues
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, Path }
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._

/**
 * `llm4s.mcp.servers.<name>`: each section read into the [[MCPServerConfig]] the code factories build, each refused
 * with an error naming the section and the field, and no credential (`apiKey`, a header, an `env` value) in an error
 * or a `toString`.
 */
class MCPServersConfigLoaderSpec extends AnyWordSpec with Matchers with EitherValues {

  /**
   * `hocon` over every `reference.conf`, resolved against `env` alone, as an application's config is: what
   * `ReferenceConfig.withEnv` builds, as a `Config`.
   */
  private def config(hocon: String, env: Map[String, String] = Map.empty): Config =
    ConfigFactory
      .parseString(hocon)
      .withFallback(ConfigFactory.parseResourcesAnySyntax("reference"))
      .withFallback(ConfigFactory.parseMap(env.asJava))
      .resolve(ConfigResolveOptions.defaults().setUseSystemEnvironment(false))

  private def one(name: String, hocon: String, env: Map[String, String] = Map.empty): MCPServerConfig =
    MCPServersConfigLoader.load(config(hocon, env), name).fold(e => fail(e.message), identity)

  private def refused(name: String, hocon: String, env: Map[String, String] = Map.empty): ConfigurationError =
    MCPServersConfigLoader.load(config(hocon, env), name) match {
      case Left(e: ConfigurationError) => e
      case other                       => fail(s"expected a ConfigurationError, got $other")
    }

  private def keyFile(content: String): Path = {
    val file = Files.createTempFile("mcp-key", ".txt")
    file.toFile.deleteOnExit()
    Files.write(file, content.getBytes(StandardCharsets.UTF_8))
  }

  private def http(server: MCPServerConfig): MCPHttpOptions = server.transport match {
    case t: StreamableHTTPTransport => t.http
    case t: SSETransport            => t.http
    case other                      => fail(s"not an HTTP transport: $other")
  }

  private def bearer(server: MCPServerConfig): String =
    http(server).apiKey.getOrElse(fail("no apiKey")).current().fold(e => fail(e.message), _.asKey)

  // ---- each transport, as the factories build it

  "a stdio section" should {

    "read every field into what MCPServerConfig.stdio builds" in {
      val server = one(
        "files",
        """llm4s.mcp.servers.files {
          |  transport          = "stdio"
          |  command            = ["npx", "-y", "@modelcontextprotocol/server-filesystem@2025.8.21", "/data"]
          |  env                = { LOG_LEVEL = "debug" }
          |  workingDirectory   = "/srv/mcp"
          |  inheritEnvironment = true
          |  timeout            = 45s
          |  trustAnnotations   = true
          |}""".stripMargin
      )

      server shouldBe MCPServerConfig.stdio(
        name = "files",
        command = Seq("npx", "-y", "@modelcontextprotocol/server-filesystem@2025.8.21", "/data"),
        timeout = 45.seconds,
        trustAnnotations = true,
        env = Map("LOG_LEVEL" -> "debug"),
        workingDirectory = Some(Path.of("/srv/mcp")),
        inheritEnvironment = true
      )
    }

    "take the factory's defaults for what it leaves out" in {
      one("local", """llm4s.mcp.servers.local { transport = "stdio", command = ["my-server"] }""") shouldBe
        MCPServerConfig.stdio("local", Seq("my-server"))
    }

    "read an env value from a variable, and leave out one that is unset" in {
      val hocon =
        """llm4s.mcp.servers.gh {
          |  transport = "stdio"
          |  command   = ["github-mcp-server", "stdio"]
          |  env       = { GITHUB_PERSONAL_ACCESS_TOKEN = ${?GITHUB_TOKEN}, GITHUB_HOST = ${?GITHUB_HOST} }
          |}""".stripMargin

      val transport = one("gh", hocon, Map("GITHUB_TOKEN" -> "ghp_from_the_environment")).transport
      transport.asInstanceOf[StdioTransport].env shouldBe Map(
        "GITHUB_PERSONAL_ACCESS_TOKEN" -> "ghp_from_the_environment"
      )
    }
  }

  "a streamable-http section" should {

    "read into what MCPServerConfig.streamableHTTP builds" in {
      one(
        "remote",
        """llm4s.mcp.servers.remote { transport = "streamable-http", url = "https://mcp.example.com/mcp" }"""
      ) shouldBe MCPServerConfig.streamableHTTP("remote", "https://mcp.example.com/mcp")
    }

    "read headers, timeout and trustAnnotations" in {
      one(
        "remote",
        """llm4s.mcp.servers.remote {
          |  transport        = "streamable-http"
          |  url              = "http://localhost:8080/mcp"
          |  headers          = { "X-Team" = "research", "X-Trace" = "on" }
          |  timeout          = 2 minutes
          |  trustAnnotations = true
          |}""".stripMargin
      ) shouldBe MCPServerConfig.streamableHTTP(
        "remote",
        "http://localhost:8080/mcp",
        timeout = 2.minutes,
        trustAnnotations = true,
        http = MCPHttpOptions(headers = Map("X-Team" -> "research", "X-Trace" -> "on"))
      )
    }
  }

  "an sse section" should {

    "read into what MCPServerConfig.sse builds" in {
      one(
        "legacy",
        """llm4s.mcp.servers.legacy {
          |  transport = "sse"
          |  url       = "http://localhost:8080/mcp/sse"
          |  headers   = { "X-Team" = "research" }
          |}""".stripMargin
      ) shouldBe MCPServerConfig.sse(
        "legacy",
        "http://localhost:8080/mcp/sse",
        http = MCPHttpOptions(headers = Map("X-Team" -> "research"))
      )
    }
  }

  "onToolChange and toolPrefix" should {

    "set the fields the factories leave at their defaults" in {
      one(
        "gh",
        """llm4s.mcp.servers.gh {
          |  transport    = "stdio"
          |  command      = ["github-mcp-server", "stdio"]
          |  onToolChange = "refuse"
          |  toolPrefix   = "github_"
          |}""".stripMargin
      ) shouldBe MCPServerConfig
        .stdio("gh", Seq("github-mcp-server", "stdio"))
        .copy(onToolChange = ToolChangePolicy.Refuse)
        .withToolPrefix("github_")
    }

    "default to report and no prefix" in {
      val server = one("x", """llm4s.mcp.servers.x { transport = "stdio", command = ["s"] }""")
      server.onToolChange shouldBe ToolChangePolicy.Report
      server.toolPrefix shouldBe None
    }

    "accept report explicitly" in {
      one(
        "x",
        """llm4s.mcp.servers.x { transport = "stdio", command = ["s"], onToolChange = "report" }"""
      ).onToolChange shouldBe ToolChangePolicy.Report
    }
  }

  "resourceTool" should {

    "be set beside a toolPrefix, and be off by default" in {
      def server(more: String) =
        one("x", s"""llm4s.mcp.servers.x { transport = "stdio", command = ["s"], toolPrefix = "x_"$more }""")
      server(", resourceTool = true") shouldBe
        MCPServerConfig.stdio("x", Seq("s")).withToolPrefix("x_").withResourceTool
      server("").resourceTool shouldBe false
    }

    "be refused without a toolPrefix, or with a blank one, since its tool is named after it" in {
      for (prefix <- Seq("", """, toolPrefix = " """"))
        withClue(prefix) {
          val error =
            refused(
              "x",
              s"""llm4s.mcp.servers.x { transport = "stdio", command = ["s"], resourceTool = true$prefix }"""
            )
          error.message should include("llm4s.mcp.servers.x.resourceTool")
          error.message should include("toolPrefix")
        }
    }

    "need no toolPrefix when it is off, and be true or false" in {
      one(
        "x",
        """llm4s.mcp.servers.x { transport = "stdio", command = ["s"], resourceTool = false }"""
      ).resourceTool shouldBe
        false
      refused(
        "x",
        """llm4s.mcp.servers.x { transport = "stdio", command = ["s"], resourceTool = "maybe" }"""
      ).message should
        include("must be true or false")
    }
  }

  "maxResultChars" should {

    def section(more: String) = s"""llm4s.mcp.servers.x { transport = "stdio", command = ["s"]$more }"""

    "be read, and be the config's default when it is not set" in {
      one("x", section(", maxResultChars = 40000")).maxResultChars shouldBe 40000
      one("x", section("")).maxResultChars shouldBe MCPServerConfig.DefaultMaxResultChars
    }

    "be refused when it is not a whole number above 0" in {
      for (bad <- Seq("0", "-1", "1.5", "many", "3000000000"))
        withClue(bad) {
          val error = refused("x", section(s", maxResultChars = $bad"))
          error.message should include("llm4s.mcp.servers.x.maxResultChars must be a whole number")
        }
    }
  }

  // ---- credentials

  "apiKey" should {

    "be sent as the bearer key, the rest of the options as the factory builds them" in {
      val server = one(
        "remote",
        """llm4s.mcp.servers.remote {
          |  transport = "streamable-http"
          |  url       = "https://mcp.example.com/mcp"
          |  headers   = { "X-Team" = "research" }
          |  apiKey    = ${?REMOTE_MCP_KEY}
          |}""".stripMargin,
        Map("REMOTE_MCP_KEY" -> "remote-mcp-key-0123456789")
      )

      bearer(server) shouldBe "remote-mcp-key-0123456789"
      http(server).withApiKey(None) shouldBe MCPHttpOptions(headers = Map("X-Team" -> "research"))
      server.copy(transport = StreamableHTTPTransport("https://mcp.example.com/mcp", "remote")) shouldBe
        MCPServerConfig.streamableHTTP("remote", "https://mcp.example.com/mcp")
    }

    "be left unset when its variable is unset or blank" in {
      val hocon =
        """llm4s.mcp.servers.remote { transport = "sse", url = "https://mcp.example.com/sse", apiKey = ${?REMOTE_MCP_KEY} }"""
      http(one("remote", hocon)).apiKey shouldBe None
      http(one("remote", hocon, Map("REMOTE_MCP_KEY" -> "   "))).apiKey shouldBe None
    }

    "be refused when it holds a line break, without the key in the error" in {
      val error = refused(
        "remote",
        """llm4s.mcp.servers.remote { transport = "sse", url = "https://mcp.example.com/sse", apiKey = ${?K} }""",
        Map("K" -> "first-half-of-key\nsecond-half-of-key")
      )
      error.message should include("llm4s.mcp.servers.remote.apiKey")
      (error.message should not).include("first-half-of-key")
      (error.message should not).include("second-half-of-key")
    }

    "be refused on a stdio server, which has no HTTP request to send it with" in {
      val error = refused(
        "local",
        """llm4s.mcp.servers.local { transport = "stdio", command = ["s"], apiKey = "stdio-key-0123456789" }"""
      )
      error.message should include("llm4s.mcp.servers.local.apiKey")
      (error.message should not).include("stdio-key-0123456789")
    }
  }

  "apiKeyFile" should {

    "be read at load and again when the file changes" in {
      val file = keyFile("file-key-0123456789\n")
      val server = one(
        "remote",
        s"""llm4s.mcp.servers.remote { transport = "streamable-http", url = "https://mcp.example.com/mcp", apiKeyFile = "${file.toString
            .replace("\\", "\\\\")}" }"""
      )

      bearer(server) shouldBe "file-key-0123456789"
      Files.write(file, "rotated-key-0123456789".getBytes(StandardCharsets.UTF_8))
      Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 5000))
      bearer(server) shouldBe "rotated-key-0123456789"
    }

    "be refused at load when the file is missing, naming the field" in {
      val missing = Files.createTempDirectory("mcp-keys").resolve("absent.txt")
      val error = refused(
        "remote",
        s"""llm4s.mcp.servers.remote { transport = "sse", url = "https://mcp.example.com/sse", apiKeyFile = "${missing.toString
            .replace("\\", "\\\\")}" }"""
      )
      error.message should include("llm4s.mcp.servers.remote.apiKeyFile")
    }

    "be refused beside apiKey, naming both fields and neither value" in {
      val file = keyFile("file-key-0123456789")
      val error = refused(
        "remote",
        s"""llm4s.mcp.servers.remote {
           |  transport  = "streamable-http"
           |  url        = "https://mcp.example.com/mcp"
           |  apiKey     = "inline-key-0123456789"
           |  apiKeyFile = "${file.toString.replace("\\", "\\\\")}"
           |}""".stripMargin
      )
      error.message should include("llm4s.mcp.servers.remote")
      error.message should include("apiKey and apiKeyFile")
      (error.message should not).include("inline-key-0123456789")
      (error.message should not).include("file-key-0123456789")
    }
  }

  // ---- durations

  "timeout" should {

    "accept the HOCON duration forms" in {
      def timeout(value: String): FiniteDuration =
        one("x", s"""llm4s.mcp.servers.x { transport = "stdio", command = ["s"], timeout = $value }""").timeout

      timeout("90s") shouldBe 90.seconds
      timeout("2 minutes") shouldBe 2.minutes
      timeout("1500ms") shouldBe 1500.millis
      timeout("5000") shouldBe 5.seconds // a bare number is milliseconds, as everywhere in HOCON
    }

    "refuse a negative or zero timeout, naming the field" in {
      Seq("-5s", "0s").foreach { value =>
        val error = refused("x", s"""llm4s.mcp.servers.x { transport = "stdio", command = ["s"], timeout = $value }""")
        error.message should include("llm4s.mcp.servers.x.timeout")
        error.message should include("positive")
      }
    }

    "refuse a value that is not a duration, naming the field" in {
      val error = refused("x", """llm4s.mcp.servers.x { transport = "stdio", command = ["s"], timeout = "soon" }""")
      error.message should include("llm4s.mcp.servers.x.timeout")
      error.message should include("duration")
    }
  }

  // ---- refusals

  "a section" should {

    "be refused with an unknown transport, naming the field and the choices" in {
      val error = refused("x", """llm4s.mcp.servers.x { transport = "websocket", url = "https://e.example/mcp" }""")
      error.message should include("llm4s.mcp.servers.x.transport")
      error.message should include("websocket")
      error.message should include("stdio")
      error.message should include("streamable-http")
      error.message should include("sse")
      error.missingKeys shouldBe Seq("llm4s.mcp.servers.x.transport")
    }

    "quote an unknown transport only as far as a bound, however long it is" in {
      val long  = "w" * 10000
      val error = refused("x", s"""llm4s.mcp.servers.x { transport = "$long", url = "https://e.example/mcp" }""")
      error.message.length should be < 600
    }

    "be refused without a transport" in {
      val error = refused("x", """llm4s.mcp.servers.x { url = "https://e.example/mcp" }""")
      error.message should include("llm4s.mcp.servers.x.transport")
      error.missingKeys shouldBe Seq("llm4s.mcp.servers.x.transport")
    }

    "be refused as stdio without a command, or with an empty one" in {
      Seq(
        """llm4s.mcp.servers.x { transport = "stdio" }""",
        """llm4s.mcp.servers.x { transport = "stdio", command = [] }""",
        """llm4s.mcp.servers.x { transport = "stdio", command = ["  "] }"""
      ).foreach { hocon =>
        val error = refused("x", hocon)
        error.message should include("llm4s.mcp.servers.x.command")
        error.missingKeys shouldBe Seq("llm4s.mcp.servers.x.command")
      }
    }

    "be refused when command is a string rather than a list" in {
      val error = refused("x", """llm4s.mcp.servers.x { transport = "stdio", command = "npx my-server" }""")
      error.message should include("llm4s.mcp.servers.x.command")
      error.message should include("list")
    }

    "be refused as HTTP without a url" in {
      Seq("streamable-http", "sse").foreach { transport =>
        val error = refused("x", s"""llm4s.mcp.servers.x { transport = "$transport" }""")
        error.message should include("llm4s.mcp.servers.x.url")
        error.missingKeys shouldBe Seq("llm4s.mcp.servers.x.url")
      }
    }

    "be refused with a url that is not http or https, without quoting it" in {
      val error =
        refused("x", """llm4s.mcp.servers.x { transport = "sse", url = "ftp://user:url-secret-0123@e.example/mcp" }""")
      error.message should include("llm4s.mcp.servers.x.url")
      (error.message should not).include("url-secret-0123")
    }

    "be refused with a key it does not read, suggesting the nearest" in {
      val error = refused("x", """llm4s.mcp.servers.x { transport = "stdio", command = ["s"], timout = 5s }""")
      error.message should include("llm4s.mcp.servers.x.timout")
      error.message should include("timeout")
    }

    "be refused with a key of another transport" in {
      val stdio =
        refused("x", """llm4s.mcp.servers.x { transport = "stdio", command = ["s"], url = "https://e.example" }""")
      stdio.message should include("llm4s.mcp.servers.x.url")
      stdio.message should include("stdio")

      val sse =
        refused("x", """llm4s.mcp.servers.x { transport = "sse", url = "https://e.example", command = ["s"] }""")
      sse.message should include("llm4s.mcp.servers.x.command")
    }

    "be refused with an onToolChange other than report or refuse" in {
      val error =
        refused("x", """llm4s.mcp.servers.x { transport = "stdio", command = ["s"], onToolChange = "ignore" }""")
      error.message should include("llm4s.mcp.servers.x.onToolChange")
      error.message should include("report")
      error.message should include("refuse")
    }

    "be refused with a boolean field that is not a boolean" in {
      val error =
        refused("x", """llm4s.mcp.servers.x { transport = "stdio", command = ["s"], trustAnnotations = "maybe" }""")
      error.message should include("llm4s.mcp.servers.x.trustAnnotations")
    }

    "be refused when it is not an object" in {
      val error = refused("x", """llm4s.mcp.servers.x = 42""")
      error.message should include("llm4s.mcp.servers.x")
    }

    "report every problem it has, not only the first" in {
      val error = refused("x", """llm4s.mcp.servers.x { transport = "stdio", timeout = -1s }""")
      error.message should include("llm4s.mcp.servers.x.command")
      error.message should include("llm4s.mcp.servers.x.timeout")
    }
  }

  // ---- secrets

  "a credential" should {

    val withSecrets =
      """llm4s.mcp.servers {
        |  remote {
        |    transport = "streamable-http"
        |    url       = "https://mcp.example.com/mcp"
        |    headers   = { "X-Api-Token" = "header-secret-0123456789" }
        |    apiKey    = "apikey-secret-0123456789"
        |    timeout   = -1s
        |  }
        |  local {
        |    transport = "stdio"
        |    command   = ["server"]
        |    env       = { TOKEN = "env-secret-0123456789" }
        |    timeout   = -1s
        |  }
        |}""".stripMargin

    val secrets = Seq("header-secret-0123456789", "apikey-secret-0123456789", "env-secret-0123456789")

    "never appear in an error, of one section or of all" in {
      val errors = Seq(
        refused("remote", withSecrets),
        refused("local", withSecrets),
        MCPServersConfigLoader.load(config(withSecrets)).left.value
      )
      errors.foreach { error =>
        secrets.foreach { secret =>
          (error.message should not).include(secret)
          (error.formatted should not).include(secret)
        }
      }
    }

    "never appear in an error about the type of the field that holds it" in {
      val cases = Seq(
        "remote" -> """transport = "streamable-http", url = "https://mcp.example.com/mcp", headers = "type-secret-1"""",
        "remote" -> """transport = "streamable-http", url = "https://mcp.example.com/mcp", apiKey = { k = "type-secret-2" }""",
        "remote" -> """transport = "streamable-http", url = "https://mcp.example.com/mcp", apiKey = ["type-secret-3"]""",
        "local" -> """transport = "stdio", command = ["server"], env = "type-secret-4"""",
        "local" -> """transport = "stdio", command = ["server"], env = { T = { s = "type-secret-5" } }""",
        "remote" -> """transport = "streamable-http", url = "https://mcp.example.com/mcp", headers = { X = ["type-secret-6"] }"""
      )
      cases.zipWithIndex.foreach { case ((name, body), i) =>
        val error = refused(name, s"llm4s.mcp.servers.$name { $body }")
        error.message should include(s"llm4s.mcp.servers.$name")
        (error.message should not).include(s"type-secret-${i + 1}")
        (error.formatted should not).include(s"type-secret-${i + 1}")
      }
    }

    "never appear in the toString of what is loaded" in {
      val valid  = withSecrets.replace("timeout   = -1s", "")
      val loaded = MCPServersConfigLoader.load(config(valid)).fold(e => fail(e.message), identity)
      loaded.map(_.name) shouldBe Seq("local", "remote")
      loaded.foreach { server =>
        secrets.foreach { secret =>
          (server.toString should not).include(secret)
          (server.transport.toString should not).include(secret)
        }
      }
      loaded.find(_.name == "local").get.transport.toString should include("TOKEN")
    }

    "never appear in the toString of a stdio command's arguments" in {
      val transport = one(
        "local",
        """llm4s.mcp.servers.local { transport = "stdio", command = ["server", "--token", "arg-secret-1"] }"""
      ).transport
      (transport.toString should not).include("arg-secret-1")
      transport.toString should include("server with 2 argument(s)")
    }
  }

  // ---- the whole block

  "load(config)" should {

    "be empty when no server is configured" in {
      MCPServersConfigLoader.load(config("")).value shouldBe Seq.empty
    }

    "keep an unquoted number in env, headers or command as it is written" in {
      one(
        "local",
        """llm4s.mcp.servers.local {
          |  transport = "stdio"
          |  command   = ["server", 007, 1e3]
          |  env       = { PIN = 0123, RATIO = 1.10, ON = true }
          |}""".stripMargin
      ) shouldBe MCPServerConfig.stdio(
        "local",
        Seq("server", "007", "1e3"),
        env = Map("PIN" -> "0123", "RATIO" -> "1.10", "ON" -> "true")
      )
      http(
        one(
          "remote",
          """llm4s.mcp.servers.remote {
            |  transport = "streamable-http"
            |  url       = "https://mcp.example.com/mcp"
            |  headers   = { "X-Api-Version" = 1.10 }
            |}""".stripMargin
        )
      ).headers shouldBe Map("X-Api-Version" -> "1.10")
    }

    "be empty when the whole block is set to null" in {
      MCPServersConfigLoader.load(config("llm4s.mcp.servers = null")).value shouldBe Seq.empty
    }

    "return every server, in name order" in {
      val hocon =
        """llm4s.mcp.servers {
          |  zeta  { transport = "stdio", command = ["z"] }
          |  alpha { transport = "sse", url = "https://a.example/sse" }
          |  mid   { transport = "streamable-http", url = "https://m.example/mcp" }
          |}""".stripMargin
      MCPServersConfigLoader.load(config(hocon)).value shouldBe Seq(
        MCPServerConfig.sse("alpha", "https://a.example/sse"),
        MCPServerConfig.streamableHTTP("mid", "https://m.example/mcp"),
        MCPServerConfig.stdio("zeta", Seq("z"))
      )
    }

    "fail naming each invalid section, while each valid one still loads on its own" in {
      val hocon =
        """llm4s.mcp.servers {
          |  good { transport = "stdio", command = ["g"] }
          |  bad1 { transport = "sse" }
          |  bad2 { transport = "stdio", command = ["b"], timeout = -3s }
          |}""".stripMargin

      val error = MCPServersConfigLoader.load(config(hocon)).left.value
      error.message should include("llm4s.mcp.servers.bad1.url")
      error.message should include("llm4s.mcp.servers.bad2.timeout")
      (error.message should not).include("llm4s.mcp.servers.good")

      MCPServersConfigLoader.load(config(hocon), "good").value shouldBe MCPServerConfig.stdio("good", Seq("g"))
    }

    "fail when llm4s.mcp.servers is not an object" in {
      val error = MCPServersConfigLoader.load(config("""llm4s.mcp.servers = ["a"]""")).left.value
      error.message should include("llm4s.mcp.servers")
    }

    "resolve an optional substitution in a config just parsed, as Llm4sConfig.from does" in {
      val parsed = ConfigFactory.parseString(
        """llm4s.mcp.servers.x { transport = "stdio", command = ["s"], env { T = ${?LLM4S_MCP_SPEC_UNSET_VARIABLE} } }"""
      )
      MCPServersConfigLoader.load(parsed, "x").value shouldBe MCPServerConfig.stdio("x", Seq("s"))
      MCPServersConfigLoader.load(parsed).value shouldBe Seq(MCPServerConfig.stdio("x", Seq("s")))
    }

    "apply a system property over the given config, as Llm4sConfig.from does" in {
      val property = "llm4s.mcp.servers.overridden.toolPrefix"
      val parsed = ConfigFactory.parseString(
        """llm4s.mcp.servers.overridden { transport = "stdio", command = ["s"], toolPrefix = "file" }"""
      )
      // invalidateCaches reloads the system properties Typesafe Config caches, so it follows each change
      System.setProperty(property, "property")
      ConfigFactory.invalidateCaches()
      val loaded = scala.util.Try(MCPServersConfigLoader.load(parsed, "overridden"))
      System.clearProperty(property)
      ConfigFactory.invalidateCaches()
      loaded.get.value.toolPrefix shouldBe Some("property")
    }

    "never quote a resolved credential in the error for a config that cannot be resolved" in {
      val parsed = ConfigFactory.parseString(
        """secret = "sk-mcp-secret-1"
          |llm4s.mcp.servers.remote {
          |  transport = "streamable-http"
          |  url       = "https://mcp.example.com/mcp"
          |  apiKey    = ${secret} []
          |}""".stripMargin
      )
      Seq(MCPServersConfigLoader.load(parsed).left.value, MCPServersConfigLoader.load(parsed, "remote").left.value)
        .foreach { error =>
          error shouldBe a[ConfigurationError]
          (error.message should not).include("sk-mcp-secret-1")
          (error.formatted should not).include("sk-mcp-secret-1")
        }
    }

    "fail rather than throw on a config with an unresolved substitution" in {
      val unresolved = ConfigFactory.parseString(
        """llm4s.mcp.servers.x { transport = "stdio", command = [${MISSING_COMMAND}] }"""
      )
      MCPServersConfigLoader.load(unresolved).left.value shouldBe a[ConfigurationError]
      MCPServersConfigLoader.load(unresolved, "x").left.value shouldBe a[ConfigurationError]
    }
  }

  "load(config, name)" should {

    "fail for a name that is not configured, naming the ones that are" in {
      val hocon =
        """llm4s.mcp.servers {
          |  alpha { transport = "stdio", command = ["a"] }
          |  beta  { transport = "stdio", command = ["b"] }
          |}""".stripMargin
      val error = refused("gamma", hocon)
      error.message should include("llm4s.mcp.servers.gamma")
      error.message should include("alpha")
      error.message should include("beta")
    }

    "name at most a bounded number of the configured sections" in {
      val hocon =
        (1 to 500).map(i => s"""llm4s.mcp.servers.server$i { transport = "stdio", command = ["s"] }""").mkString("\n")
      refused("absent", hocon).message.length should be < 1000
    }

    "read a name that needs quoting in a path" in {
      one("a.b", """llm4s.mcp.servers."a.b" { transport = "stdio", command = ["s"] }""") shouldBe
        MCPServerConfig.stdio("a.b", Seq("s"))
    }
  }

  // ---- layering

  "application.conf" should {

    "override and extend a server another layer, such as a reference.conf, declares" in {
      val reference = ConfigFactory.parseString(
        """llm4s.mcp.servers.search {
          |  transport = "streamable-http"
          |  url       = "https://mcp.example.com/mcp"
          |  timeout   = 10s
          |}""".stripMargin
      )
      val application = ConfigFactory.parseString(
        """llm4s.mcp.servers.search {
          |  timeout = 60s
          |  headers = { "X-Team" = "research" }
          |}""".stripMargin
      )

      MCPServersConfigLoader.load(application.withFallback(reference).resolve(), "search").value shouldBe
        MCPServerConfig.streamableHTTP(
          "search",
          "https://mcp.example.com/mcp",
          timeout = 60.seconds,
          http = MCPHttpOptions(headers = Map("X-Team" -> "research"))
        )
    }

    "remove a server another layer declares when it sets the section to null" in {
      val reference = ConfigFactory.parseString(
        """llm4s.mcp.servers {
          |  search { transport = "streamable-http", url = "https://mcp.example.com/mcp" }
          |  local  { transport = "stdio", command = ["server"] }
          |}""".stripMargin
      )
      val application = ConfigFactory.parseString("llm4s.mcp.servers.search = null")
      val merged      = application.withFallback(reference).resolve()

      MCPServersConfigLoader.load(merged).value shouldBe Seq(MCPServerConfig.stdio("local", Seq("server")))
      val error = MCPServersConfigLoader.load(merged, "search").left.value
      error.message should startWith("No MCP server llm4s.mcp.servers.search")
      error.message should include("'local'")
      (error.message should not).include("'search'")
    }

    "drop a field, an env variable or a header another layer sets when it sets it to null" in {
      val reference = ConfigFactory.parseString(
        """llm4s.mcp.servers {
          |  search {
          |    transport = "streamable-http"
          |    url       = "https://mcp.example.com/mcp"
          |    headers   = { "X-Team" = "research", "X-Debug" = "1" }
          |  }
          |  local { transport = "stdio", command = ["server"], env = { DEBUG = "1", MODE = "fast" } }
          |}""".stripMargin
      )
      val application = ConfigFactory.parseString(
        """llm4s.mcp.servers {
          |  search.headers."X-Debug" = null
          |  local {
          |    env.DEBUG = null
          |    url       = null
          |  }
          |}""".stripMargin
      )
      val merged = application.withFallback(reference).resolve()

      MCPServersConfigLoader.load(merged, "search").value shouldBe
        MCPServerConfig.streamableHTTP(
          "search",
          "https://mcp.example.com/mcp",
          http = MCPHttpOptions(headers = Map("X-Team" -> "research"))
        )
      MCPServersConfigLoader.load(merged, "local").value shouldBe
        MCPServerConfig.stdio("local", Seq("server"), env = Map("MODE" -> "fast"))
    }
  }
}
