package org.llm4s.mcp

import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, Path, Paths }
import scala.concurrent.duration.*

/**
 * An llm4s tool set launched as a subprocess (#3403): [[StdioToolServerMain]] serves tools with [[MCPStdioServer]],
 * and llm4s's own stdio client lists and calls them. A call the client times out is cancelled on the server
 * (#3402). The JVM is started with its classpath in an argument file, so the command stays short on Windows.
 */
class MCPStdioServerProcessSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll {

  private val dir: Path = Files.createTempDirectory("llm4s-mcp-stdio-server")

  private val javaLauncher: String = {
    val bin = Paths.get(System.getProperty("java.home"), "bin")
    Seq("java.exe", "java").map(bin.resolve).find(Files.exists(_)).getOrElse(bin.resolve("java")).toString
  }

  // `java @file` reads the options from the file: the test classpath, quoted, with `\` doubled as the format asks
  private val argFile: Path = {
    val cp = sys.props
      .get("llm4s.test.classpathFile") // sbt 2's forked tests run in a worker: the build writes the classpath (#3191)
      .map(f => _root_.java.nio.file.Files.readString(_root_.java.nio.file.Paths.get(f)).trim)
      .getOrElse(System.getProperty("java.class.path"))
      .replace("\\", "\\\\")
    val file = dir.resolve("java.args")
    Files.writeString(file, s"""-cp "$cp"""", StandardCharsets.UTF_8)
    file
  }

  private def command(marker: Path): Seq[String] =
    Seq(
      javaLauncher,
      "-XX:TieredStopAtLevel=1",
      s"@$argFile",
      StdioToolServerMain.getClass.getName.stripSuffix("$"),
      marker.toString
    )

  override def afterAll(): Unit =
    Files.walk(dir).sorted(java.util.Comparator.reverseOrder()).forEach(p => Files.deleteIfExists(p): Unit)

  "An llm4s tool set served over stdio" should "be listed and called by an MCP client that launches it" in {
    val marker = dir.resolve("listed")
    val client = new MCPClientImpl(MCPServerConfig.stdio("stdio-tools", command(marker), 60.seconds))
    try {
      val tools = client.getTools().fold(e => fail(e.formatted), identity)
      tools.map(_.name) should contain theSameElementsAs Seq("echo", "stall")
      // echo prints to System.out while it runs: the reply still parses, so nothing but JSON-RPC reached stdout
      tools.find(_.name == "echo").get.execute(ujson.Obj("text" -> "hi")) shouldBe Right(ujson.Str("hi"))
    } finally client.close()
  }

  it should "have its resources and prompts listed and read by an MCP client that launches it" in {
    val client = new MCPClientImpl(MCPServerConfig.stdio("stdio-tools", command(dir.resolve("read")), 60.seconds))
    try {
      client.listResources() shouldBe Right(Seq(MCPResource("test://note", "note")))
      // the resource prints to System.out as it is read: the reply still parses
      client.readResource("test://note") shouldBe Right(Seq(MCPResourceContents.Text("test://note", "a note")))
      client.listPrompts() shouldBe Right(Seq(MCPPrompt("greet")))
      client.getPrompt("greet", Map.empty).map(_.messages.map(_.content)) shouldBe Right(Seq("Say hello"))
    } finally client.close()
  }

  it should "write nothing but JSON-RPC to standard output, though Console was used before serve() and a tool printlns" in {
    val process =
      new ProcessBuilder(command(dir.resolve("raw"))*).redirectError(ProcessBuilder.Redirect.DISCARD).start()
    val in                       = process.getOutputStream
    def send(line: String): Unit = in.write((line + "\n").getBytes(StandardCharsets.UTF_8))
    send("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18"}}""")
    send("""{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"echo","arguments":{"text":"hi"}}}""")
    in.flush()
    val out = new java.io.BufferedReader(new java.io.InputStreamReader(process.getInputStream, StandardCharsets.UTF_8))
    // both replies, then the end of input ends the session, and whatever else reached stdout is read
    val replies = List(out.readLine(), out.readLine())
    in.close()
    val lines = replies ++ Iterator.continually(out.readLine()).takeWhile(_ != null).toList
    process.waitFor(30, java.util.concurrent.TimeUnit.SECONDS) shouldBe true
    lines.foreach { line =>
      withClue(s"a line on stdout: $line") {
        scala.util.Try(ujson.read(line)("jsonrpc")).toOption shouldBe Some(ujson.Str("2.0"))
      }
    }
    lines.size shouldBe 2
    ujson.read(lines(1))("result")("content")(0)("text") shouldBe ujson.Str("hi")
  }

  it should "stop a call the client timed out, on notifications/cancelled" in {
    val marker = dir.resolve("timed-out")
    val client = new MCPClientImpl(MCPServerConfig.stdio("stdio-tools", command(marker), 15.seconds))
    try {
      // the first request starts the JVM; list the tools before the short-timeout call
      val stall = client.getTools().fold(e => fail(e.formatted), _.find(_.name == "stall").get)
      stall.execute(ujson.Obj()).isLeft shouldBe true
      val deadline = System.nanoTime() + 20.seconds.toNanos
      while (!Files.exists(marker) && System.nanoTime() < deadline) Thread.sleep(50)
      withClue("the server's tool was never interrupted: ") {
        Files.exists(marker) shouldBe true
      }
    } finally client.close()
  }
}
