package org.llm4s.mcp

// scalafix:off DisableSyntax.NoConfigFactory
import com.typesafe.config.ConfigFactory
// scalafix:on DisableSyntax.NoConfigFactory
import org.llm4s.error.ConfigurationError
import org.llm4s.security.Secret
import org.llm4s.toolapi._
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import scala.util.Using

/**
 * [[MCPToolRegistry.fromConfig]]: a registry of the servers `llm4s.mcp.servers` declares, end to end against an
 * in-process [[MCPServer]] that requires a bearer key, read from the `apiKeyFile` the section names.
 */
class MCPToolRegistryFromConfigSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll {

  private val serverKey         = "registry-config-key-0123456789"
  private var server: MCPServer = _

  override def beforeAll(): Unit = {
    val ping = ToolBuilder[String]("ping", "Returns pong", Schema.`object`[Map[String, Any]]("No parameters"))
      .withHandler(_ => Right("pong"))
      .build()
      .fold(e => fail(e.formatted), identity)
    server =
      new MCPServer(MCPServerOptions(0, "/mcp", "ConfigServer", "1.0.0", apiKey = Some(Secret(serverKey))), Seq(ping))
    server.start().fold(e => throw e, _ => ())
  }

  override def afterAll(): Unit =
    if (server != null) server.stop()

  private def hocon(keyFile: java.nio.file.Path): String =
    s"""llm4s.mcp.servers.local {
       |  transport  = "streamable-http"
       |  url        = "http://127.0.0.1:${server.boundPort}/mcp"
       |  apiKeyFile = "${keyFile.toString.replace("\\", "\\\\")}"
       |  toolPrefix = "local_"
       |}""".stripMargin

  "MCPToolRegistry.fromConfig" should "offer the tools of each configured server, sending its key" in {
    val keyFile = Files.createTempFile("mcp-registry-key", ".txt")
    keyFile.toFile.deleteOnExit()
    Files.write(keyFile, serverKey.getBytes(StandardCharsets.UTF_8))

    val registry = MCPToolRegistry.fromConfig(ConfigFactory.parseString(hocon(keyFile)))
    registry.isRight shouldBe true
    Using.resource(registry.toOption.get) { r =>
      r.getAllTools.map(_.name) shouldBe Seq("local_ping")
      r.execute(ToolCallRequest("local_ping", ujson.Obj())) shouldBe Right(ujson.Str("pong"))
    }
  }

  it should "pass the local tools and startup choice to the registry" in {
    val keyFile = Files.createTempFile("mcp-registry-key", ".txt")
    keyFile.toFile.deleteOnExit()
    Files.write(keyFile, serverKey.getBytes(StandardCharsets.UTF_8))
    val echo = ToolBuilder[String]("echo", "Echoes", Schema.`object`[Map[String, Any]]("No parameters"))
      .withHandler(_ => Right("echoed"))
      .build()
      .fold(e => fail(e.formatted), identity)

    val registry = MCPToolRegistry.fromConfig(
      ConfigFactory.parseString(hocon(keyFile)),
      localTools = Seq(echo),
      initializeOnStartup = false
    )
    Using.resource(registry.fold(e => fail(e.message), identity)) { r =>
      r.getAllTools.map(_.name).toSet shouldBe Set("echo", "local_ping")
    }
  }

  it should "build no registry when a section is invalid" in {
    val result = MCPToolRegistry.fromConfig(
      ConfigFactory.parseString("""llm4s.mcp.servers.broken { transport = "streamable-http" }""")
    )
    result.left.toOption.get shouldBe a[ConfigurationError]
    result.left.toOption.get.message should include("llm4s.mcp.servers.broken.url")
  }
}
