package org.llm4s.mcp

// scalafix:off DisableSyntax.NoConfigFactory
import com.typesafe.config.{ Config, ConfigFactory, ConfigResolveOptions }
// scalafix:on DisableSyntax.NoConfigFactory
import org.llm4s.config.MCPServersConfigLoader
import org.llm4s.testutil.GuideMirror
import org.llm4s.toolapi.{ Schema, ToolBuilder, ToolFunction }
import org.llm4s.types.ProviderModelTypes.asKey
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import scala.concurrent.duration._

/**
 * `docs/guide/mcp.md`'s "Declaring servers in application.conf": the page's HOCON block loads into the configs the
 * code factories build, and its Scala block runs as written, as does the one in "Inside an HTTP server you already
 * have". Change the guide and this spec together.
 */
@org.llm4s.tags.DocsSpec
class MCPServersGuideSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val Page = "docs/guide/mcp.md"

  /** The page's `hocon` block that declares `llm4s.mcp.servers`. */
  private lazy val pageHocon: String = {
    val text   = GuideMirror.read(Page)
    val blocks = "(?s)```hocon\\r?\\n(.*?)```".r.findAllMatchIn(text).map(_.group(1)).toVector
    blocks.find(_.contains("llm4s.mcp.servers")).getOrElse(fail(s"$Page has no hocon block for llm4s.mcp.servers"))
  }

  private val keyFile = {
    val file = Files.createTempFile("search-mcp-key", ".txt")
    file.toFile.deleteOnExit()
    Files.write(file, "search-guide-key-0123456789".getBytes(StandardCharsets.UTF_8))
  }

  /**
   * The page's block as an application's config, with `GITHUB_TOKEN` as the only environment variable and the key
   * file the page names replaced by one that exists here: the replacement is itself an application.conf override.
   */
  private def pageConfig: Config =
    ConfigFactory
      .parseString(s"""llm4s.mcp.servers.search.apiKeyFile = "${keyFile.toString.replace("\\", "\\\\")}"""")
      .withFallback(ConfigFactory.parseString(pageHocon))
      .withFallback(ConfigFactory.parseString("GITHUB_TOKEN = guide-github-token-0123456789"))
      .resolve(ConfigResolveOptions.defaults().setUseSystemEnvironment(false))

  "the guide's HOCON block" should "load into the servers the factories build" in {
    val servers = MCPServersConfigLoader.load(pageConfig).value
    servers.map(_.name) shouldBe Seq("github", "playwright", "search")

    servers(0) shouldBe MCPServerConfig
      .stdio(
        "github",
        Seq("docker", "run", "-i", "--rm", "-e", "GITHUB_PERSONAL_ACCESS_TOKEN", "ghcr.io/github/github-mcp-server"),
        env = Map("GITHUB_PERSONAL_ACCESS_TOKEN" -> "guide-github-token-0123456789")
      )
      .copy(onToolChange = ToolChangePolicy.Refuse)
      .withToolPrefix("github_")

    servers(1) shouldBe MCPServerConfig.stdio("playwright", Seq("npx", "@playwright/mcp@0.0.86"), timeout = 60.seconds)

    val search    = servers(2)
    val transport = search.transport.asInstanceOf[StreamableHTTPTransport]
    transport.url shouldBe "https://mcp.example.com/mcp"
    transport.http.headers shouldBe Map("X-Team" -> "research")
    transport.http.apiKey.map(_.current().map(_.asKey)) shouldBe Some(Right("search-guide-key-0123456789"))
    search.timeout shouldBe 30.seconds
  }

  it should "refuse the search server while the key file it names does not exist" in {
    val asWritten =
      ConfigFactory.parseString(pageHocon).resolve(ConfigResolveOptions.defaults().setUseSystemEnvironment(false))
    MCPServersConfigLoader.load(asWritten, "search").left.value.message should include(
      "llm4s.mcp.servers.search.apiKeyFile"
    )
    MCPServersConfigLoader.load(asWritten, "playwright").isRight shouldBe true
  }

  "the guide's Scala block" should "run as written" in {
    val config = pageConfig

    // guide-block
    // Every server under llm4s.mcp.servers, in name order; a Left names each invalid section and field
    val servers = MCPServersConfigLoader.load(config)

    // One server, checked on its own: another section's mistake does not stop it loading
    val search = MCPServersConfigLoader.load(config, "search")

    // A registry of every configured server; it takes the constructor's other arguments too
    val registry = MCPToolRegistry.fromConfig(config, initializeOnStartup = false)
    // end-guide-block

    servers.value.map(_.name) shouldBe Seq("github", "playwright", "search")
    search.value.name shouldBe "search"
    registry.value.close()
  }

  "the guide's block on a route of another HTTP server" should "run as written" in {
    // guide-block
    final case class Project(id: String)

    // Your own code: which project a token belongs to, and the tools for one project
    trait Projects {
      def byToken(token: String): Option[Project]
      def tools(project: Project): Seq[ToolFunction[?]]
    }

    class ProjectAccess(projects: Projects) extends MCPAccess[Project] {
      // Asked on every request, so a withdrawn token stops working at once. None is answered 401
      def authenticate(request: MCPHttpRequest): Option[Project] =
        request.bearerToken.flatMap(token => projects.byToken(token))

      // Built for the caller, so its tools can only reach its own project
      def tools(project: Project): Seq[MCPServedTool] =
        projects.tools(project).map(tool => MCPServedTool(tool))

      override def instructions(project: Project): Option[String] =
        Some("Call list_tasks first. Every tool works on one project.")
    }

    def mcpHandler(projects: Projects): MCPHttpHandler[Project] = {
      // The host names you serve. Without them the handler does not check Host
      val options = MCPHandlerOptions(name = "projects", version = "1.0.0").withAllowedHosts(Set("api.example.com"))
      new MCPHttpHandler(options, new ProjectAccess(projects))
    }

    // In the route for POST, GET and DELETE on /mcp, with what your HTTP server read. Send the answer back as it is
    def answer(
      handler: MCPHttpHandler[Project],
      method: String,
      path: String,
      headers: Map[String, String],
      body: Array[Byte]
    ): MCPHttpResponse =
      handler.handle(MCPHttpRequest(method, path, headers, body))
    // end-guide-block

    val handler = mcpHandler(new Projects {
      def byToken(token: String): Option[Project] = Option.when(token == "project-7-token")(Project("7"))
      def tools(project: Project): Seq[ToolFunction[?]] = Seq(
        ToolBuilder[String]("list_tasks", "Lists the tasks", Schema.`object`[Map[String, Any]]("No parameters"))
          .withHandler(_ => Right(s"tasks of project ${project.id}"))
          .build()
          .fold(e => fail(e.formatted), identity)
      )
    })
    val call = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"list_tasks","arguments":{}}}"""
    def send(token: String, host: String = "api.example.com") = answer(
      handler,
      "POST",
      "/mcp",
      Map("Host" -> host, "Authorization" -> s"Bearer $token", "Content-Type" -> "application/json"),
      call.getBytes(StandardCharsets.UTF_8)
    )
    new String(send("project-7-token").body, StandardCharsets.UTF_8) should include("tasks of project 7")
    send("another-token").status shouldBe 401
    send("project-7-token", host = "evil.example").status shouldBe 403
  }

  "this spec" should "copy the guide's code as the page shows it" in {
    GuideMirror.missingFromPage(Page, "modules/mcp/src/test/scala/org/llm4s/mcp/MCPServersGuideSpec.scala") shouldBe
      empty
  }
}
