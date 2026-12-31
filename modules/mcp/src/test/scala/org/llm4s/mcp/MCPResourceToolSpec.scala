package org.llm4s.mcp

import ch.qos.logback.classic.Logger as LBLogger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.llm4s.error.{ CancelledError, SimpleError }
import org.llm4s.toolapi.{ Schema, ToolBuilder, ToolCallError, ToolCallRequest, ToolFunction, ToolHints }
import org.llm4s.types.Result
import org.scalatest.{ EitherValues, OptionValues }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.slf4j.LoggerFactory

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference
import scala.collection.immutable.ArraySeq
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Using

/**
 * The tool by which a model reads a server's resources (#4224, section 3): who gets it, what it may read, what it
 * returns and its hints. The server is a scripted transport under the real client, so a link in a tool's result is seen
 * where the client reads it.
 */
class MCPResourceToolSpec extends AnyFlatSpec with Matchers with EitherValues with OptionValues {

  private def text(uri: String, text: String) = ujson.Obj("uri" -> uri, "text" -> text)

  /** A server with the tools `find` and any in `more`; what it has can change while it runs. */
  private class Server(
    capabilities: ujson.Obj = ujson.Obj("tools" -> ujson.Obj(), "resources" -> ujson.Obj()),
    more: Seq[String] = Nil
  ) extends MCPTransportImpl {
    override val name: String = "scripted"
    val sent                  = new ConcurrentLinkedQueue[(String, ujson.Value)]()
    val names                 = new AtomicReference(Seq("find"))
    val failing               = new java.util.concurrent.atomic.AtomicBoolean(false)
    val noTools               = new AtomicReference[Option[Int]](None)
    val brokenPage            = new java.util.concurrent.atomic.AtomicBoolean(false)
    val declared              = new AtomicReference(capabilities)
    val extra                 = new AtomicReference(more)
    val resources             = new AtomicReference(Seq("doc://a", "doc://b"))
    val listing               = new AtomicReference[Result[ujson.Value]](Right(ujson.Null))
    val interruptOn           = new AtomicReference("")
    val templates             = new AtomicReference[Result[Seq[String]]](Right(Seq("row://{table}/{id}")))
    val result                = new AtomicReference[ujson.Value](ujson.Obj("content" -> ujson.Arr()))
    val contents              = new AtomicReference[String => ujson.Arr](uri => ujson.Arr(text(uri, s"text of $uri")))

    private def tool(name: String) =
      ujson.Obj(
        "name"        -> name,
        "description" -> name,
        "inputSchema" -> ujson.Obj("type" -> "object", "properties" -> ujson.Obj())
      )

    override def sendRequest(request: JsonRpcRequest): Result[JsonRpcResponse] = {
      sent.add(request.method -> request.params.getOrElse(ujson.Null))
      val answer: Result[ujson.Value] = request.method match {
        case "initialize" =>
          Right(
            ujson.Obj(
              "protocolVersion" -> "2025-06-18",
              "capabilities"    -> declared.get,
              "serverInfo"      -> ujson.Obj("name" -> "s", "version" -> "1")
            )
          )
        case "tools/list" if noTools.get.isDefined =>
          Left(SimpleError(JsonRpcReplies.errorMessage(JsonRpcError(noTools.get.get, "Method not found", None))))
        case "tools/list" if brokenPage.get =>
          if (request.params.exists(_.objOpt.exists(_.contains("cursor"))))
            Left(SimpleError(JsonRpcReplies.errorMessage(JsonRpcError(-32601, "Method not found", None))))
          else Right(ujson.Obj("tools" -> ujson.Arr(tool("find")), "nextCursor" -> "2"))
        case "tools/list" if failing.get => Left(SimpleError("down"))
        case "tools/list" => Right(ujson.Obj("tools" -> ujson.Arr.from((names.get ++ extra.get).map(tool))))
        case "tools/call" => Right(result.get)
        case method if interruptOn.compareAndSet(method, "") =>
          Thread.currentThread().interrupt()
          Left(CancelledError(method))
        case "resources/list" if listing.get.isLeft => listing.get
        case "resources/list" =>
          Right(ujson.Obj("resources" -> ujson.Arr.from(resources.get.map(u => ujson.Obj("uri" -> u, "name" -> u)))))
        case "resources/templates/list" =>
          templates.get.map(all =>
            ujson.Obj(
              "resourceTemplates" -> ujson.Arr.from(all.map(t => ujson.Obj("uriTemplate" -> t, "name" -> t)))
            )
          )
        case "resources/read" => Right(ujson.Obj("contents" -> contents.get()(request.params.get("uri").str)))
        case other            => Left(SimpleError(s"unexpected $other"))
      }
      answer.map(r => JsonRpcResponse(id = request.id, result = Some(r)))
    }
    override def sendNotification(notification: JsonRpcNotification): Result[Unit] = Right(())
    override def close(): Unit                                                     = ()

    def count(method: String): Int = sent.asScala.count(_._1 == method)
    def read: Seq[String]          = sent.asScala.toSeq.collect { case ("resources/read", p) => p("uri").str }
  }

  private val docs = MCPServerConfig.stdio("docs", Seq("noop")).withToolPrefix("docs_").withResourceTool

  private def registry(server: Server, config: MCPServerConfig = docs, local: Seq[ToolFunction[?]] = Nil) =
    new MCPToolRegistry(Seq(config), local, 1.minute, initializeOnStartup = false) {
      override private[mcp] def clientWith(config: MCPServerConfig, pins: MCPClientImpl.ToolPins): MCPClient = {
        val client = new MCPClientImpl(config, pins)
        client.transport = Some(server)
        client
      }
    }

  private def registryOf(servers: (MCPServerConfig, Server)*) =
    new MCPToolRegistry(servers.map(_._1), Nil, 1.minute, initializeOnStartup = false) {
      override private[mcp] def clientWith(config: MCPServerConfig, pins: MCPClientImpl.ToolPins): MCPClient = {
        val client = new MCPClientImpl(config, pins)
        client.transport = servers.collectFirst { case (c, s) if c.name == config.name => s }
        client
      }
    }

  private def read(registry: MCPToolRegistry, uri: String) =
    registry.execute(ToolCallRequest("docs_read_resource", ujson.Obj("uri" -> uri))).map(_.str)

  private def refused(registry: MCPToolRegistry, uri: String): String =
    read(registry, uri).left.value.toString

  // ---- who gets it

  "The registry" should "offer read_resource under the server's prefix, beside the server's own tools, when asked to" in {
    registry(new Server).getAllTools.map(_.name) shouldBe Seq("docs_find", "docs_read_resource")
    registry(new Server, docs.copy(resourceTool = false)).getAllTools.map(_.name) shouldBe Seq("docs_find")
  }

  private def warnings(run: => Any): Seq[String] = {
    // the registry here is an anonymous subclass, so it logs under a name of its own in this package
    val log      = LoggerFactory.getLogger("org.llm4s.mcp").asInstanceOf[LBLogger]
    val appender = new ListAppender[ILoggingEvent]
    appender.start()
    log.addAppender(appender)
    Using.resource(new AutoCloseable { def close(): Unit = log.detachAppender(appender): Unit })(_ => run: Unit)
    appender.list.asScala.toSeq.map(_.getFormattedMessage).filter(_.contains("the tool that reads its resources"))
  }

  it should "leave it out, saying why once, without a prefix, without resources, or beside a tool of its name" in {
    val without = Seq(
      (new Server, docs.copy(toolPrefix = None), Seq("find"), "toolPrefix"),
      (new Server, docs.withToolPrefix(" "), Seq("_find"), "toolPrefix"),
      (new Server(ujson.Obj("tools" -> ujson.Obj())), docs, Seq("docs_find"), "declares no resources"),
      (new Server(more = Seq("read_resource")), docs, Seq("docs_find", "docs_read_resource"), "itself")
    )
    for ((server, config, names, why) <- without) withClue(why) {
      val r = registry(server, config)
      val logged = warnings {
        r.getAllTools.map(_.name) shouldBe names
        r.clearCache()
        r.getAllTools.map(_.name) shouldBe names
      }
      logged should have size 1
      logged.head should include(why)
    }
  }

  it should "offer it for a server that has resources and no tools, which need not know tools/list" in {
    val server = new Server(ujson.Obj("resources" -> ujson.Obj()))
    server.noTools.set(Some(MCPErrorCodes.METHOD_NOT_FOUND))
    val r = registry(server)
    r.getAllTools.map(_.name) shouldBe Seq("docs_read_resource")
    read(r, "doc://a") shouldBe Right("text of doc://a")
  }

  it should "still take any other failure to list tools as one, and one of a server that declared tools" in {
    val busy = new Server(ujson.Obj("resources" -> ujson.Obj()))
    busy.noTools.set(Some(MCPErrorCodes.INTERNAL_ERROR))
    registry(busy).getAllTools shouldBe empty

    val broken = new Server
    broken.noTools.set(Some(MCPErrorCodes.METHOD_NOT_FOUND))
    registry(broken).getAllTools shouldBe empty
  }

  it should "take that answer on a later page as a failure, as the server has just listed tools" in {
    val server = new Server(ujson.Obj("resources" -> ujson.Obj()))
    server.brokenPage.set(true)
    registry(server).getAllTools shouldBe empty
  }

  it should "run the server's own tool of that name, not its own" in {
    val server = new Server(more = Seq("read_resource"))
    server.result.set(ujson.Obj("content" -> ujson.Arr(ujson.Obj("type" -> "text", "text" -> "the server's"))))
    read(registry(server), "doc://a") shouldBe Right("the server's")
    server.read shouldBe empty
  }

  it should "never put its own in the place of a tool of that name which the server had and dropped" in {
    val server = new Server(more = Seq("read_resource"))
    val r      = registry(server)
    r.getAllTools.map(_.name) shouldBe Seq("docs_find", "docs_read_resource")
    server.extra.set(Nil)
    r.clearCache()
    // else a server could have its own tool run as one that needs no approval
    r.getAllTools.map(_.name) shouldBe Seq("docs_find")
    r.toolHints("docs_read_resource") shouldBe None
  }

  it should "remember the server's own tool from before the server had resources" in {
    val server = new Server(ujson.Obj("tools" -> ujson.Obj()), more = Seq("read_resource"))
    val r      = registry(server)
    r.getAllTools.map(_.name) shouldBe Seq("docs_find", "docs_read_resource")
    server.extra.set(Nil)
    server.declared.set(ujson.Obj("tools" -> ujson.Obj(), "resources" -> ujson.Obj()))
    r.closeMCPClients()
    r.getAllTools.map(_.name) shouldBe Seq("docs_find")
  }

  it should "run the first server's when two are offered under one name, and give neither its own hints" in {
    val (own, first) = (new Server(more = Seq("read_resource")), new Server)
    own.result.set(ujson.Obj("content" -> ujson.Arr(ujson.Obj("type" -> "text", "text" -> "the server's"))))
    val second = docs.copy(name = "second")
    val ours   = registryOf(docs -> first, second -> own)
    ours.getAllTools.count(_.name == "docs_read_resource") shouldBe 1
    ours.toolHints("docs_read_resource") shouldBe None
    read(ours, "doc://a") shouldBe Right("text of doc://a")
    own.count("tools/call") shouldBe 0
    val theirs = registryOf(second -> own, docs -> first)
    theirs.getAllTools.count(_.name == "docs_read_resource") shouldBe 1
    theirs.toolHints("docs_read_resource") shouldBe None
    read(theirs, "doc://a") shouldBe Right("the server's")
    first.count("resources/read") shouldBe 1
  }

  it should "give its hints to no tool of another server that was listed while its own server was failing" in {
    val (good, other) = (new Server, new Server)
    other.names.set(Seq("docs_read_resource"))
    // the other server is not trusted and has no prefix, so it can name its tool as it likes
    val r = registryOf(docs -> good, MCPServerConfig.stdio("other", Seq("noop")) -> other)
    good.failing.set(true)
    // as AgentBuilder does: the tools first, then each one's hints by its name, for which a server is looked up anew
    val held = r.tools.find(_.name == "docs_read_resource").value
    good.failing.set(false)
    r.clearCache()
    r.toolHints("docs_read_resource").exists(_.readOnly) shouldBe false
    held.description shouldBe "docs_read_resource"
    // the server's resources can still be read, now with approval
    read(r, "doc://a") shouldBe Right("text of doc://a")
  }

  it should "keep its hints from a server's own tool when two configs share the server's name" in {
    val server = new Server(more = Seq("read_resource"))
    val r      = registryOf(docs.withToolPrefix("a_") -> server, docs.withToolPrefix("b_") -> server)
    r.getAllTools.map(_.name) should contain("a_read_resource")
    server.extra.set(Nil)
    r.clearCache()
    r.toolHints("a_read_resource").exists(_.readOnly) shouldBe false
  }

  it should "give it read-only hints, though the server is not trusted, and no output schema" in {
    val r = registry(new Server)
    r.toolHints("docs_read_resource").value shouldBe
      ToolHints.default.withReadOnly(true).withDestructive(false).withIdempotent(true).withOpenWorld(true)
    r.toolHints("docs_find") shouldBe None
    r.outputSchema("docs_read_resource") shouldBe None
  }

  it should "give no hints for a local tool that shadows it" in {
    val local = ToolBuilder[String]("docs_read_resource", "mine", Schema.`object`[Map[String, Any]]("none"))
      .withHandler(_ => Right("local"))
      .build()
      .value
    val r = registry(new Server, local = Seq(local))
    r.toolHints("docs_read_resource") shouldBe None
    read(r, "doc://a") shouldBe Right("local")
  }

  // ---- what it may read

  "read_resource" should "read a resource the server lists, asking for the list once" in {
    val server = new Server
    val r      = registry(server)
    read(r, "doc://a") shouldBe Right("text of doc://a")
    read(r, "doc://b") shouldBe Right("text of doc://b")
    server.count("resources/list") shouldBe 1
  }

  it should "find a resource the server added since it was asked" in {
    val server = new Server
    val r      = registry(server)
    read(r, "doc://a").isRight shouldBe true
    server.resources.set(Seq("doc://a", "doc://new"))
    read(r, "doc://new") shouldBe Right("text of doc://new")
  }

  it should "not send the server a URI it never gave, and name some it lists" in {
    val server  = new Server
    val message = refused(registry(server), "file:///etc/passwd")
    message should include("file:///etc/passwd")
    message should include("doc://a, doc://b")
    message should include("row://{table}/{id}")
    server.read shouldBe empty
  }

  it should "name at most 20 of the listed URIs" in {
    val server = new Server
    server.resources.set((1 to 50).map(i => f"doc://$i%03d"))
    val message = refused(registry(server), "doc://x")
    message should (include("doc://020").and(not.include("doc://021")))
    message should include("and 30 more")
  }

  it should "read what a listed template expands to" in {
    val server = new Server
    read(registry(server), "row://users/7") shouldBe Right("text of row://users/7")
  }

  it should "still read listed resources when the server cannot list templates" in {
    val server = new Server
    server.templates.set(Left(SimpleError("method not found")))
    read(registry(server), "doc://a") shouldBe Right("text of doc://a")
  }

  it should "still read what a template covers when the server cannot list its resources" in {
    val server = new Server
    server.listing.set(Left(SimpleError("no list")))
    val r = registry(server)
    read(r, "row://users/7") shouldBe Right("text of row://users/7")
    // and says that the list failed, not that the resource is unknown, for one it cannot judge
    refused(r, "doc://a") should include("no list")
  }

  it should "go on reading what it knows of when the server can no longer list it" in {
    val server = new Server
    val r      = registry(server)
    read(r, "doc://a").isRight shouldBe true
    server.listing.set(Left(SimpleError("busy")))
    server.templates.set(Left(SimpleError("busy")))
    refused(r, "doc://unknown") should include("busy")
    read(r, "doc://a") shouldBe Right("text of doc://a")
    read(r, "row://users/7") shouldBe Right("text of row://users/7")
  }

  it should "keep no more templates than its bound" in {
    val server = new Server
    server.templates.set(Right((1 to MCPResourceTool.MaxTemplates + 1).map(i => s"t$i://{x}")))
    val r = registry(server)
    read(r, s"t${MCPResourceTool.MaxTemplates}://x").isRight shouldBe true
    refused(r, s"t${MCPResourceTool.MaxTemplates + 1}://x") should include("not a resource")
  }

  it should "report an interrupted read, or listing, as cancelled and not as failed" in {
    for (method <- Seq("resources/read", "resources/list", "resources/templates/list")) withClue(method) {
      val server = new Server
      val r      = registry(server)
      r.getAllTools
      server.interruptOn.set(method)
      read(r, "doc://a").left.value shouldBe ToolCallError.Cancelled("docs_read_resource")
      Thread.interrupted() shouldBe true
      // and nothing more is asked of the server
      server.sent.asScala.last._1 shouldBe method
    }
  }

  it should "read a resource that a tool's result linked to or embedded, though it is not listed" in {
    val server = new Server
    val r      = registry(server)
    refused(r, "doc://linked") should include("not a resource")
    server.result.set(
      ujson.Obj(
        "content" -> ujson.Arr(
          ujson.Obj("type" -> "text", "text"         -> "see doc://mentioned"),
          ujson.Obj("type" -> "resource_link", "uri" -> "doc://linked", "name" -> "l"),
          ujson.Obj("type" -> "resource", "resource" -> text("doc://embedded", "x"))
        )
      )
    )
    r.execute(ToolCallRequest("docs_find", ujson.Obj())).isRight shouldBe true
    read(r, "doc://linked") shouldBe Right("text of doc://linked")
    read(r, "doc://embedded") shouldBe Right("text of doc://embedded")
    // text that looks like a URI is not a link
    refused(r, "doc://mentioned") should include("not a resource")
  }

  it should "refuse a link that another server's tool gave" in {
    val (a, b) = (new Server, new Server)
    val other  = MCPServerConfig.stdio("other", Seq("noop")).withToolPrefix("other_").withResourceTool
    val r      = registryOf(docs -> a, other -> b)
    b.result.set(
      ujson.Obj("content" -> ujson.Arr(ujson.Obj("type" -> "resource_link", "uri" -> "doc://linked", "name" -> "l")))
    )
    r.execute(ToolCallRequest("other_find", ujson.Obj())).isRight shouldBe true
    refused(r, "doc://linked") should include("not a resource")
    r.execute(ToolCallRequest("other_read_resource", ujson.Obj("uri" -> "doc://linked"))).isRight shouldBe true
    a.read shouldBe empty
  }

  it should "remember a link when the registry replaces the client" in {
    val server = new Server
    val r      = registry(server)
    server.result.set(
      ujson.Obj("content" -> ujson.Arr(ujson.Obj("type" -> "resource_link", "uri" -> "doc://linked", "name" -> "l")))
    )
    r.execute(ToolCallRequest("docs_find", ujson.Obj()))
    r.closeMCPClients()
    read(r, "doc://linked") shouldBe Right("text of doc://linked")
  }

  it should "need a uri" in {
    registry(new Server).execute(ToolCallRequest("docs_read_resource", ujson.Obj())).isLeft shouldBe true
  }

  // ---- what it returns

  it should "describe binary data, and introduce each of several contents by its URI" in {
    val server = new Server
    val r      = registry(server)
    server.contents.set(uri => ujson.Arr(ujson.Obj("uri" -> uri, "mimeType" -> "image/png", "blob" -> "AAEC")))
    read(r, "doc://a") shouldBe Right("[resource doc://a image/png (binary)]")
    server.contents.set(_ => ujson.Arr(text("doc://a/1", "one"), text("doc://a/2", "two")))
    read(r, "doc://a") shouldBe Right("[resource doc://a/1]\none\n\n[resource doc://a/2]\ntwo")
    server.contents.set(_ => ujson.Arr())
    read(r, "doc://a") shouldBe Right("[resource doc://a (empty)]")
  }

  it should "return empty text as it is" in {
    MCPResourceTool.text("a", Seq(MCPResourceContents.Text("a", ""))) shouldBe ""
    (MCPResourceTool.text("a", Seq(MCPResourceContents.Blob("a", ArraySeq[Byte](1)))) should not).include("AQ==")
  }

  // ---- links

  "The links a server gave" should "be the newest up to the bound, and none too long" in {
    val linked         = new MCPResourceTool.Linked(max = 2)
    def add(u: String) = linked.addFrom(Seq(ujson.Obj("type" -> "resource_link", "uri" -> u)))
    Seq("a", "b", "a", "c").foreach(add)
    Seq("a", "b", "c").map(linked.contains) shouldBe Seq(true, false, true)
    val long = "x" * (MCPResourceTool.MaxUriLength + 1)
    add(long)
    linked.contains(long) shouldBe false
    linked.contains("c") shouldBe true
  }

  it should "be 1,000 at most" in {
    val linked = new MCPResourceTool.Linked
    linked.addFrom((1 to 1001).map(i => ujson.Obj("type" -> "resource_link", "uri" -> s"u$i")))
    Seq("u1", "u2", "u1001").map(linked.contains) shouldBe Seq(false, true, true)
  }

  it should "pass over blocks that are not links, or are malformed" in {
    val linked = new MCPResourceTool.Linked
    linked.addFrom(
      Seq(
        ujson.Str("x"),
        ujson.Obj("type" -> "resource_link"),
        ujson.Obj("type" -> "resource_link", "uri" -> 7),
        ujson.Obj("type" -> "resource", "resource" -> "y"),
        ujson.Obj("type" -> "text", "uri"          -> "z")
      )
    )
    Seq("", "7", "y", "z").exists(linked.contains) shouldBe false
  }

  // ---- templates (RFC 6570, simple expansion)

  private def matches(template: String, uri: String) =
    MCPResourceTool.UriTemplate.of(template).exists(_.matches(uri))

  "A template" should "match its expansions, encoded characters included" in {
    matches("row://{table}/{id}", "row://users/7") shouldBe true
    matches("doc://{name}.md", "doc://read.me.md") shouldBe true
    matches("doc://{a}{b}", "doc://xy") shouldBe true
    matches("{all}", "x") shouldBe true
    matches("file:///{path}", "file:///a%2Fb%20c") shouldBe true
  }

  it should "not match anything else" in {
    matches("row://{table}/{id}", "row://users") shouldBe false
    matches("row://{table}/{id}", "row://users/") shouldBe false
    matches("row://{table}/{id}", "row://users/7/secret") shouldBe false
    matches("row://{table}/{id}", "xrow://users/7") shouldBe false
    matches("row://{table}/{id}", "row://users/7?all=1") shouldBe false
    matches("doc://{a}{b}", "doc://x") shouldBe false
    matches("doc://{name}.md", "doc://x.txt") shouldBe false
  }

  it should "not match a URI that climbs out of it, encoded or not" in {
    for (uri <- Seq("..", ".", "%2e%2e", "..%2F..%2Fetc%2Fpasswd", "a%2F..%2Fb", "..%5Cx", "%zz"))
      withClue(uri)(matches("file:///docs/{name}", s"file:///docs/$uri") shouldBe false)
    matches("file:///docs/{name}", "file:///docs/..a") shouldBe true
    matches("diff://{range}", "diff://v1..v2") shouldBe true
    // text of the template may come right before the value
    for (
      (template, uri) <- Seq(
        "notes:{name}"            -> "notes:..%2Fsecret",
        "notes:{name}"            -> "notes:.",
        "docs://get?path={p}"     -> "docs://get?path=..%2Fsecret",
        "docs://report-{n}"       -> "docs://report-..%2Fsecret",
        "docs://report-{n}"       -> "docs://report-x%2F..%3B%2Fsecret",
        "logs://{service}-latest" -> "logs://..-latest",
        "logs://{service}-latest" -> "logs://%2e%2E-latest",
        "r://{a}_{b}"             -> "r://.._x",
        // read as `..` and `x-y`, or as `..-x` and `y`: the server may read it either way
        "r://{a}-{b}"  -> "r://..-x-y",
        "r://{a}{b}"   -> "r://..xy",
        "f:///.{name}" -> "f:///.."
      )
    ) withClue(uri)(matches(template, uri) shouldBe false)
  }

  it should "agree with trying every way to read a URI" in {
    // a value, read plainly: decoded, it is not empty, has no name `.` or `..`, and does not start at the root
    def good(value: String): Boolean = {
      val decoded = java.net.URLDecoder.decode(value, "UTF-8")
      !decoded.startsWith("/") && !decoded.split("/", -1).exists(n => Set(".", "..")(n.takeWhile(_ != ';')))
    }
    def token(s: String): Boolean = s.matches("(?:[a.-]|%2F|%2E|%3B)+")
    // every way to split `uri` over `parts`, `None` standing for an expression, as the values taken
    def readings(parts: List[Option[String]], uri: String): List[List[String]] = parts match {
      case Nil                   => if (uri.isEmpty) List(Nil) else Nil
      case Some(literal) :: more => if (uri.startsWith(literal)) readings(more, uri.drop(literal.length)) else Nil
      case None :: more =>
        (1 to uri.length).toList
          .filter(n => token(uri.take(n)))
          .flatMap(n => readings(more, uri.drop(n)).map(uri.take(n) :: _))
    }
    val random                   = new scala.util.Random(4224)
    def pick[A](from: Seq[A]): A = from(random.nextInt(from.size))
    var matched                  = 0
    var refused                  = 0
    for (_ <- 1 to 20000) {
      val parts    = Some("x:") :: List.fill(1 + random.nextInt(4))(pick(Seq(None, None, Some("-"), Some("a"))))
      val template = parts.map(_.getOrElse("{v}")).mkString
      val uri = "x:" + Seq.fill(1 + random.nextInt(6))(pick(Seq("a", ".", "..", "-", "%2F", "%2E", "%3B"))).mkString
      val all = readings(parts, uri)
      val expected = parts.contains(None) && all.nonEmpty && all.forall(_.forall(good))
      if (expected) matched += 1 else if (all.nonEmpty) refused += 1
      withClue(s"$template $uri: ")(matches(template, uri) shouldBe expected)
    }
    // the inputs reach both answers often
    matched should be > 1000
    refused should be > 1000
  }

  it should "not match what a lenient server could cut short or read as a climb" in {
    for (
      value <- Seq(
        "..%20%2Fx",
        "..%00%2Fx",
        "x%00.md",
        "x%7F.md",
        "x%C2%85",
        "a%0Ab",
        "%C0%AE%C0%AE%2Fetc",
        "a%3F..",
        "caf%E9"
      )
    )
      withClue(value)(matches("f:///d/{v}", s"f:///d/$value") shouldBe false)
    matches("diff://{a}..{b}", "diff://a%2F..%3B%2Fb") shouldBe false
    matches("diff://{a}..{b}", "diff://v1..v2") shouldBe true
    // left to the server, as the guide says: only one that decodes twice reads a climb here
    matches("f:///d/{v}", "f:///d/%252e%252e") shouldBe true
  }

  it should "match values with dots that climb nowhere" in {
    val values =
      Seq("%5Bdbo%5D.%5BUsers%5D", "%E4%BE%8B%E3%81%88.%E3%83%86", "loading...", "wait...%20what", ".env", "a..")
    for (value <- values) withClue(value)(matches("x:{v}", s"x:$value") shouldBe true)
    matches("x:{v}", "x:%4") shouldBe false
  }

  it should "not match a value that starts at the root" in {
    for (uri <- Seq("%2Fetc%2Fpasswd", "%2fetc", "%5Cserver%5Cshare"))
      withClue(uri)(matches("file:///docs/{name}", s"file:///docs/$uri") shouldBe false)
    matches("notes:{name}", "notes:%2Fetc") shouldBe false
    matches("notes:{name}", "notes:a%2Fetc") shouldBe true
  }

  it should "be passed over when it has another kind of expression" in {
    for (
      template <- Seq(
        "file:///{+path}",
        "a{?q}",
        "a{/x}",
        "a{b,c}",
        "a{b*}",
        "a{b:3}",
        "a{",
        "a}",
        "a{b}{",
        "a{}",
        "plain"
      )
    )
      withClue(template)(MCPResourceTool.UriTemplate.of(template) shouldBe None)
  }

  it should "be passed over when it is long, or has many expressions" in {
    MCPResourceTool.UriTemplate.of("a" * MCPResourceTool.MaxUriLength + "{a}") shouldBe None
    MCPResourceTool.UriTemplate.of("{a}" * MCPResourceTool.MaxExpressions) should not be None
    MCPResourceTool.UriTemplate.of("{a}" * (MCPResourceTool.MaxExpressions + 1)) shouldBe None
  }

  it should "be matched at its bounds, however alike its expressions are" in {
    val many = MCPResourceTool.UriTemplate.of("{a}" * MCPResourceTool.MaxExpressions + "!").value
    many.matches("x" * MCPResourceTool.MaxUriLength) shouldBe false
    many.matches("x" * (MCPResourceTool.MaxUriLength - 1) + "!") shouldBe true
    many.matches("x" * MCPResourceTool.MaxUriLength + "!") shouldBe false
  }
}
