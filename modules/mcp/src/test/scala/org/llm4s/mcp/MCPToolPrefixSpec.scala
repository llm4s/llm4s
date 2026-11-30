package org.llm4s.mcp

import org.llm4s.toolapi._
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration.*

/**
 * An optional per-server tool-name prefix (#3404): two servers' tools of the same name are both offered, each under
 * its prefixed name, and each call reaches its own server under the tool's own name. Without a prefix the names are
 * unchanged. A prefixed name stays within the providers' rules: letters, digits, `_` and `-`, at most 64 characters.
 */
class MCPToolPrefixSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll {

  private val noArgs = Schema.`object`[Map[String, Any]]("No parameters")

  private def answering(name: String, answer: String): ToolFunction[_] =
    ToolBuilder[String](name, s"$name tool", noArgs)
      .withHandler(_ => Right(answer))
      .build()
      .fold(e => fail(e.formatted), identity)

  private var servers: Seq[MCPServer] = Nil

  private def start(
    name: String,
    tools: Seq[ToolFunction[_]],
    annotations: Map[String, MCPToolAnnotations] = Map.empty
  ) = {
    val server = new MCPServer(MCPServerOptions(0, "/mcp", name, "1.0.0"), tools, annotations)
    server.start().fold(e => throw e, _ => ())
    servers :+= server
    s"http://127.0.0.1:${server.boundPort}/mcp"
  }

  private lazy val githubUrl =
    start(
      "github",
      Seq(answering("search", "from github")),
      Map("search" -> MCPToolAnnotations(readOnlyHint = Some(true)))
    )
  private lazy val jiraUrl = start("jira", Seq(answering("search", "from jira"), answering("x.y/z", "odd name")))

  override def afterAll(): Unit = servers.foreach(_.stop())

  private def registry(configs: MCPServerConfig*) =
    new MCPToolRegistry(configs, Seq.empty, 5.minutes, initializeOnStartup = false)

  "MCPToolRegistry" should "offer two servers' tools of the same name under their prefixes, each calling its own server" in {
    val r = registry(
      MCPServerConfig
        .streamableHTTP("github", githubUrl, 10.seconds, trustAnnotations = true)
        .withToolPrefix("github_"),
      MCPServerConfig.streamableHTTP("jira", jiraUrl, 10.seconds).withToolPrefix("jira_")
    )
    try {
      (r.getAllTools.map(_.name) should contain).allOf("github_search", "jira_search", "jira_x_y_z")
      r.execute(ToolCallRequest("github_search", ujson.Obj())) shouldBe Right(ujson.Str("from github"))
      r.execute(ToolCallRequest("jira_search", ujson.Obj())) shouldBe Right(ujson.Str("from jira"))
      r.execute(ToolCallRequest("jira_x_y_z", ujson.Obj())) shouldBe Right(ujson.Str("odd name"))
      r.execute(ToolCallRequest("search", ujson.Obj())).isLeft shouldBe true
    } finally r.close()
  }

  it should "report a prefixed tool's hints by its prefixed name" in {
    val r = registry(
      MCPServerConfig.streamableHTTP("github", githubUrl, 10.seconds, trustAnnotations = true).withToolPrefix("gh-")
    )
    try {
      r.toolHints("gh-search").map(_.readOnly) shouldBe Some(true)
      r.toolHints("search") shouldBe None
    } finally r.close()
  }

  it should "leave the names unchanged without a prefix, the first server's tool shadowing the second's" in {
    val r = registry(
      MCPServerConfig.streamableHTTP("github", githubUrl, 10.seconds),
      MCPServerConfig.streamableHTTP("jira", jiraUrl, 10.seconds)
    )
    try {
      r.getAllTools.map(_.name) should contain theSameElementsAs Seq("search", "x.y/z")
      r.execute(ToolCallRequest("search", ujson.Obj())) shouldBe Right(ujson.Str("from github"))
    } finally r.close()
  }

  "MCPToolNames.prefixed" should "replace characters a provider refuses" in {
    MCPToolNames.prefixed("my server.", "read/file") shouldBe "my_server_read_file"
  }

  it should "shorten a long name to 64 characters, ending in a hash, so two long names stay apart" in {
    val a = MCPToolNames.prefixed("prefix_", "a" * 80)
    val b = MCPToolNames.prefixed("prefix_", "a" * 79 + "b")
    a.length shouldBe 64
    b.length shouldBe 64
    a should not be b
    a should startWith("prefix_aaa")
    (a should fullyMatch).regex("[A-Za-z0-9_-]+")
  }

  it should "keep a name of 64 characters as it is" in {
    MCPToolNames.prefixed("p_", "a" * 62) shouldBe "p_" + "a" * 62
  }
}
