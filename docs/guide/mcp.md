---
layout: page
title: MCP Client and Server
description: "Use the tools of a Model Context Protocol server in an LLM4S agent, and expose your own tools as an MCP server, with llm4s-mcp."
search_title: "Model Context Protocol (MCP) client and server in Scala"
parent: Tools and MCP
nav_order: 4
grand_parent: User Guide
type: guide
module: llm4s-mcp
---

# MCP client and server
{: .no_toc }

`llm4s-mcp` speaks the [Model Context Protocol](https://modelcontextprotocol.io) in both directions: it connects to
MCP servers and turns the tools they advertise into LLM4S tools an agent can call, and it serves your own tools to
any MCP client, such as Claude Desktop or an IDE. The module is Beta.

1. TOC
{:toc}

---

## Installation

```sbt
libraryDependencies += "org.llm4s" %% "llm4s-mcp" % "{{ site.data.project.latest_release }}"
```

It depends on `llm4s-core` only, not on the agent runtime: an MCP server's tools are plain `ToolFunction`s, which an
agent takes like any other.

## When to use MCP

Use MCP when the tools you want already exist as an MCP server (a file system, a browser, a database, a SaaS API),
or when one set of tools should serve several applications or assistants. A tool that only your application needs
is simpler as a [local tool](custom-tools): it runs in-process, with no server to start and no protocol in between.
You can mix the two: an `MCPToolRegistry` holds local tools beside the servers' tools.

## Connecting to a server

An `MCPServerConfig` names a server and says how to reach it. There is one factory per transport:

| Factory | Transport | Pick it when |
|---------|-----------|--------------|
| `MCPServerConfig.stdio(name, command)` | Starts the server as a subprocess and talks over its stdin and stdout | The server is a local program, such as one run with `npx` or `uvx` |
| `MCPServerConfig.streamableHTTP(name, url)` | Streamable HTTP (MCP 2025-03-26 and later): one endpoint for POST and GET | The server runs elsewhere and speaks the current protocol; the usual choice |
| `MCPServerConfig.sse(name, url)` | HTTP+SSE (MCP 2024-11-05): an event stream and a messages endpoint | The server only speaks the older protocol |

For both HTTP transports the client tries Streamable HTTP first. If the server refuses the `initialize` request with
a 4xx status other than 401 or 403, it falls back to HTTP+SSE at the same URL.

```scala
import org.llm4s.llmconnect.auth.ApiKeyProvider
import org.llm4s.mcp.{ MCPHttpOptions, MCPServerConfig }

import java.nio.file.Paths
import scala.concurrent.duration._

// A local server, started as a subprocess. Pin the package version: `npx` runs whatever it fetches.
val browser = MCPServerConfig.stdio(
  name = "playwright",
  command = Seq("npx", "@playwright/mcp@0.0.86"),
  timeout = 60.seconds
)
// On Windows, `npx` is a .cmd script that a process cannot start directly: use Seq("cmd", "/c", "npx", ...)

// A remote server, sent a bearer key read from a file on every request (so a rotated key is picked up)
val search = MCPServerConfig.streamableHTTP(
  name = "search",
  url = "https://mcp.example.com/mcp",
  timeout = 60.seconds,
  http = MCPHttpOptions().withApiKey(ApiKeyProvider.file(Paths.get("/run/secrets/search-mcp-key")))
)
```

Every factory takes a `timeout` (30 seconds by default; the Playwright server above gets 60), the longest one
request to the server may take, reply included. `MCPHttpOptions` also takes extra headers (`withHeader`) and an
`Llm4sHttpClient` to send with (`withHttpClient`); its `toString` shows header names, never their values.

**A stdio server does not inherit your environment.** It starts with a small allowlist of variables (such as
`PATH`, `HOME`, `USER`, `LANG` and `TMPDIR`, and their Windows counterparts) plus the ones you pass in `env`, so an
`OPENAI_API_KEY` or a cloud credential of your application never reaches a third-party server unless you hand it
over. Pass the variables
the server needs in `env`; `workingDirectory` sets where it starts. `inheritEnvironment = true` passes the JVM's whole
environment, secrets included, and is only for a server you trust with all of them.

## Declaring servers in application.conf

The same servers can be declared in configuration instead of code, one section per server under
`llm4s.mcp.servers`. The section's name is the server's name:

```hocon
llm4s.mcp.servers {
  playwright {
    transport = "stdio"
    command   = ["npx", "@playwright/mcp@0.0.86"]
    timeout   = 60s
  }

  github {
    transport    = "stdio"
    command      = ["docker", "run", "-i", "--rm", "-e", "GITHUB_PERSONAL_ACCESS_TOKEN", "ghcr.io/github/github-mcp-server"]
    env          = { GITHUB_PERSONAL_ACCESS_TOKEN = ${?GITHUB_TOKEN} }
    toolPrefix   = "github_"
    onToolChange = "refuse"
  }

  search {
    transport  = "streamable-http"
    url        = "https://mcp.example.com/mcp"
    apiKeyFile = "/run/secrets/search-mcp-key"
    headers    = { "X-Team" = "research" }
  }
}
```

| Key | Transport | Meaning |
|-----|-----------|---------|
| `transport` | all | `stdio`, `streamable-http` or `sse`; required |
| `command` | `stdio` | The command line, as a list; required |
| `env` | `stdio` | Variables set for the server, over the allowlisted ones it inherits |
| `workingDirectory` | `stdio` | Where the server starts; the JVM's directory if unset |
| `inheritEnvironment` | `stdio` | `true` passes the JVM's whole environment; `false` by default |
| `url` | `streamable-http`, `sse` | The server's endpoint, `http` or `https`; required |
| `headers` | `streamable-http`, `sse` | Sent with every request |
| `apiKey` or `apiKeyFile` | `streamable-http`, `sse` | Sent as `Authorization: Bearer`; set one, not both |
| `timeout` | all | The longest one request may take; `30s` by default |
| `trustAnnotations` | all | Whether the server's tool hints are trusted; `false` by default |
| `onToolChange` | all | `report` (the default) or `refuse`; see [a tool that changes after approval](#a-tool-that-changes-after-approval) |
| `toolPrefix` | all | Prepended to the names its tools are offered under |
| `resourceTool` | all | `true` lets [the model read its resources](#letting-the-model-read-resources); needs a `toolPrefix`. `false` by default |
| `maxResultChars` | all | The most characters of [one result](#limiting-what-one-result-gives-the-model) the model is given; 1,048,576 by default |

`apiKeyFile` is read when the section loads and again whenever the file changes, so a key a secret manager rotates
is used from the next request on. A blank `apiKey`, such as `${?VAR}` with the variable unset, counts as unset. Put a
secret in `env`, `headers` or `apiKey`, never in `command` or `url`: neither an error nor the loaded config's
`toString` shows the values of the first three. A layer above, such as `application.conf` over a library's
`reference.conf`, removes a server another layer declares by setting its section to `null`
(`llm4s.mcp.servers.search = null`).

Load them from the `Config` your application already has:

```scala
import com.typesafe.config.ConfigFactory
import org.llm4s.config.MCPServersConfigLoader
import org.llm4s.mcp.MCPToolRegistry

val config = ConfigFactory.load()

// Every server under llm4s.mcp.servers, in name order; a Left names each invalid section and field
val servers = MCPServersConfigLoader.load(config)

// One server, checked on its own: another section's mistake does not stop it loading
val search = MCPServersConfigLoader.load(config, "search")

// A registry of every configured server; it takes the constructor's other arguments too
val registry = MCPToolRegistry.fromConfig(config, initializeOnStartup = false)
```

Each section is checked as it loads, and refused with a `ConfigurationError` that names the section and the field: an
unknown transport, a `stdio` server without a `command`, an HTTP server without a `url`, both `apiKey` and
`apiKeyFile`, a timeout that is not positive, a key the section does not read (with the nearest one it does), or a key
of another transport, such as a `url` on a `stdio` server. The servers come back in name order, which is the order a
registry looks a tool name up in; give two servers that share tool names a `toolPrefix` rather than rely on it.

One invalid section fails the whole load: `MCPServersConfigLoader.load(config)` and `MCPToolRegistry.fromConfig`
return a `Left(ConfigurationError)` that names each invalid section (`llm4s.mcp.servers.search.url is missing: ...`),
and no registry is built and no server contacted. Fix the section, set it to `null`, or load the others one at a time
with `load(config, name)`, which checks only the section it names.

The given `Config` is read as `Llm4sConfig.from` reads it, through `ConfigFactory.load(config)`: JVM system properties
override it (`-Dllm4s.mcp.servers.search.timeout=60s`), every `reference.conf` sits beneath it, and `${?VAR}`
substitutions are resolved, so a config just parsed with `ConfigFactory.parseString` works as well as a loaded one.

On Windows, write `apiKeyFile` and `workingDirectory` paths with forward slashes (`"C:/secrets/search-mcp-key"`):
HOCON reads a backslash in a quoted string as an escape.

## Giving an agent the server's tools

`MCPToolRegistry` is a `ToolRegistry`: it holds your local tools and the tools of each configured server, and an agent
takes it with `withTools`. Close it when you are done, which closes the connections to the servers:

```scala
import org.llm4s.agent.Agent
import org.llm4s.mcp.{ MCPServerConfig, MCPToolRegistry }

import scala.util.Using

val server = MCPServerConfig.streamableHTTP("demo", "http://localhost:8080/mcp")

val answer = Using.resource(new MCPToolRegistry(Seq(server), localTools = myTools)) { registry =>
  for {
    agent  <- Agent.builder("mcp-agent", client).withTools(registry).build()
    result <- agent.run("Convert 100 USD to EUR")
  } yield result.answer
}
```

How the registry behaves:

- **Startup.** By default the constructor contacts every server, in parallel, and caches its tools; it returns once
  the slowest server has answered or timed out. Pass `initializeOnStartup = false` to connect on first use instead.
- **What an agent takes.** An agent takes the registry's tools, and their hints, when `withTools` is called. A server
  that is down at that moment gives that agent no tools, and tools a server adds later reach only agents built after
  them. The tools the agent did take find the server's current tool each time they run, so they follow a reconnect.
- **Lookup order.** A call runs the local tool of that name if there is one, otherwise the tool of the first
  configured server that advertises the name. A local tool shadows a server's tool of the same name.
- **Name prefixes.** When two servers offer a tool of the same name, give each a prefix with
  `.withToolPrefix("github_")` on its `MCPServerConfig`. The registry then offers its tools as `github_search` and
  so on, and calls the server with the tool's own name. A prefixed name is kept to letters, digits, `_` and `-`
  (another character becomes `_`) and to 64 characters (a longer one ends in a hash), so every provider accepts it.
  Without a prefix the names are as the server lists them.
- **Caching.** A server's tool list is kept for `cacheTTL` (10 minutes by default) and fetched again on the next
  lookup after that. `refreshCache()` fetches again at once; `clearCache()` drops every cached list.
- **A server that is down.** Its failure is logged and it contributes no tools, so the model is never offered a tool
  that cannot be called; the registry never throws during lookup. It is not dialled again for a while (1 second,
  doubling to at most a minute) so a dead server does not slow every call to a healthy one.
- **Health.** `healthCheck()` contacts each server and returns a `Map` from server name to whether it answered.

[`MCPAgentExample`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/agent/MCPAgentExample.scala)
runs an agent with a local weather tool and the tools of the demonstration server below.

## Tool hints and approval

An MCP server can annotate each tool with hints: `readOnlyHint`, `destructiveHint`, `idempotentHint` and
`openWorldHint`. The MCP specification says a client must treat these as untrusted unless the server is, so by
default LLM4S ignores them and every tool of the server's gets the conservative defaults: not read-only, destructive, not
idempotent, open-world. The tool LLM4S adds to [read resources](#letting-the-model-read-resources) has hints of its own.

Set `trustAnnotations = true` on the config of a server you operate or have reviewed, and the registry passes that
server's hints to the agent. They matter with an approval middleware: `ApprovalMiddleware.unlessReadOnly` suspends the
run for every tool call that is not read-only, so with untrusted hints every call to one of the server's tools waits for a
person:

```scala
import org.llm4s.agent.Agent
import org.llm4s.agent.graph.middleware.ApprovalMiddleware
import org.llm4s.mcp.{ MCPServerConfig, MCPToolRegistry }

// A server you run yourself: its read-only tools may skip approval
val internal = MCPServerConfig.streamableHTTP("internal", "http://localhost:8080/mcp", trustAnnotations = true)
val registry = new MCPToolRegistry(Seq(internal))

val agent = Agent
  .builder("reviewed-agent", client)
  .withTools(registry)
  .withMiddleware(ApprovalMiddleware.unlessReadOnly)
  .build()
```

[Human review](agents/human-review) shows how a suspended run is approved, rejected or edited. `ApprovalMiddleware`
and `withMiddleware` are `@Experimental`.

## Structured results and `outputSchema`

A tool can declare an `outputSchema`: the JSON Schema of the `structuredContent` its results carry. The client checks
each result against it and fails a call whose `structuredContent` is missing or does not match, naming what is wrong,
as `Tool call failed: ...`. `getToolOutputSchemas()` on the client, and `outputSchema(name)` on the registry, return
the schemas. The check covers the keywords output schemas use (`type`, `properties`, `required`,
`additionalProperties`, `items`, `enum`, `const`, the length and range bounds, `allOf`, `anyOf`, `oneOf`); a keyword
it does not check, such as `$ref` or `format`, never fails a result.

## A tool that changes after approval

A server can change a tool's description or input schema after a person approved it. The client pins a digest of each
tool's definition (its description, title, input and output schemas, and annotations, with their keys in any order)
the first time it lists the tool. The pins last as long as the client, across reconnects; an `MCPToolRegistry` keeps
them per server for its own lifetime, so a client it replaces after a failed listing keeps them too. They are held in
memory only, and taken at the first listing, not at your approval: a server that is malicious from the start is
pinned as it is. A later definition that differs is logged once per new definition, as a warning naming the server and
the tool, never the text.

By default the new definition is still used (`ToolChangePolicy.Report`). For a server you do not control, set
`onToolChange = ToolChangePolicy.Refuse` on its `MCPServerConfig` (with `.copy`, after one of its factories): a changed
tool is left out of the listing until its definition is back as pinned, and a registry refuses calls to it from its
next listing on (see the cache above). A `ToolFunction` you took from an `MCPClientImpl` listing before the change
still calls the server by name.

There is no call that accepts a changed definition. Once you have reviewed the change, a new `MCPClientImpl` or
`MCPToolRegistry` (a restart, for most applications) pins the definition the server lists then. One server's pins hold
at most 10,000 tool names; a name first listed after that is not pinned, so it is left out under `Refuse` and used
under `Report`, and a warning says so once.

## Using a server without an agent

To call a server's tools yourself, construct an `MCPClientImpl`, run the handshake with `initialize()`, then list the
tools with `getTools()`. Each tool calls the server when it runs. Calls may run at the same time, and `close()` may be
called while they do: it closes the connection, and a call that still needs one fails:

```scala
import org.llm4s.mcp.{ MCPClientImpl, MCPServerConfig }

val mcp = new MCPClientImpl(MCPServerConfig.streamableHTTP("demo", "http://localhost:8080/mcp"))

val toolNames = for {
  _     <- mcp.initialize()
  tools <- mcp.getTools()
} yield tools.map(_.name)

mcp.close()
```

[`MCPToolExample`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/mcp/MCPToolExample.scala)
calls a local tool and a server's tool through one `MCPToolRegistry`, without an agent.

## Reading resources and prompts

A server can offer more than tools: *resources*, data it names by URI, and *prompts*, messages it fills in for you.
`MCPClient` lists and reads both, and `MCPToolRegistry` has the same methods by server name, over the connection its
tools already use:

```scala
import org.llm4s.llmconnect.model.Conversation
import org.llm4s.mcp.*
import org.llm4s.types.Result

def uris(registry: MCPToolRegistry): Result[Seq[String]] = registry.listResources("docs").map(_.map(_.uri))

def review(registry: MCPToolRegistry, uri: String): Result[Conversation] =
  for {
    contents <- registry.readResource("docs", uri)
    code = contents.collect { case t: MCPResourceContents.Text => t.text }.mkString("\n")
    prompt <- registry.getPrompt("docs", "code_review", Map("code" -> code))
  } yield Conversation(prompt.messages)
```

- A resource's contents are `Text`, or `Blob` with its bytes. Over HTTP a reply is at most 10 Mi characters,
  so a binary resource over about 7.5 MB, which travels as base64, is a `Left`. `listResourceTemplates` lists the URI templates
  (`file:///{path}`) a server reads by; fill one in and pass the URI to `readResource`.
- `getPrompt` returns the server's messages as `UserMessage`s and `AssistantMessage`s. An image or audio block a user
  message can carry stays one; any other block is described as text, as in a tool's result.
- A server says in the handshake whether it has resources or prompts. One that does not is a `Left`, and is not asked.
- The text is the server's. Treat it as you would a tool's result, not as your own prompt: a server you do not trust
  can write instructions in it.
- The client does not subscribe to changes: list or read again to see them.

### Letting the model read resources

A tool can answer with a link to a resource instead of its text. The model then sees
`[resource link notes docs://notes/7 text/markdown]`, and cannot open it. Give it a tool that can:

```scala
import org.llm4s.mcp.{ MCPServerConfig, MCPToolRegistry }

val docs = MCPServerConfig
  .streamableHTTP("docs", "http://localhost:8080/mcp")
  .withToolPrefix("docs_")
  .withResourceTool

val withResources = new MCPToolRegistry(Seq(docs)) // offers docs_read_resource(uri) beside the server's tools
```

It is off by default, and needs a `toolPrefix`, so that two servers' tools have two names. The registry leaves it out,
and logs why, for a server without a prefix, one that has no resources, or one that has or had a tool of that name
itself. A server with resources and no tools gets it too.

- **What it reads.** A URI the server lists, one that fits a listed template, or one a result of its tools gave as a
  resource or a resource link. Any other is refused, and the server is not asked for it. The refusal names up to 20
  listed URIs, and as many templates, for the model to choose from. The registry remembers the last 1,000 URIs that a
  server's tools gave, except any over 2,048 characters.
- **Templates.** Only those with plain `{name}` expressions, whose values have no `/` unless it is encoded as `%2F`. A
  template with another kind, such as `{+path}`, is passed over, as is one with over 20 expressions; the first 200 of a
  server's count. A value is refused if it starts with an encoded `/` or `\`, has `.` or `..` as one of the names between
  them, or has a control character or bytes that are not UTF-8. A server must still check what it is asked for,
  above all one that decodes a URI twice: `%252e%252e` is let through.
- **Approval.** Its hints are LLM4S's, not the server's, and say read-only. So `ApprovalMiddleware.unlessReadOnly` runs
  it without asking, even for a server whose annotations you do not trust: turning it on is your consent. If another
  server offers a tool of its own under the same name, this one has no hints from then on, so an agent built later asks
  for approval; of the two, the one of the server configured first is offered. A template also lets the model send that
  server a value of its own choosing.
- **What the model gets.** Text as it is, as untrusted as any result of the server's, up to
  [the server's limit](#limiting-what-one-result-gives-the-model). Binary data is described, not sent.

### Limiting what one result gives the model

A server decides how much a tool returns, and a resource is often a whole file. `maxResultChars` is the most characters
of one result that the model is given. It covers a tool's result, the error of a call that failed, and what
`read_resource` reads:

```scala
import org.llm4s.mcp.{ MCPServerConfig, MCPToolRegistry }

val logs = MCPServerConfig
  .streamableHTTP("logs", "http://localhost:8080/mcp")
  .withMaxResultChars(40000)

val limited = new MCPToolRegistry(Seq(logs))
```

A longer result is cut, and starts with a note such as `[cut at 40000 characters: the whole result has 5000000]`. A structured
result over the limit becomes the text of its JSON, cut. What your application reads itself with `readResource` is whole.

The default is 1,048,576 characters, more than most models' context holds. Which to use depends on the agent:

- **With [`ToolOutputOffload`](agents/context-and-history#large-tool-results)**, keep the default, or at least its `maxResultBytes`
  if you raise that. It moves a result over 80,000 characters to a file that the model reads in pages, and what is cut
  here never gets there.
- **Without it**, set a lower one. The built-in tools use 40,000.

## Exposing your own tools

`MCPServer` serves a list of `ToolFunction`s over both transports at once: Streamable HTTP at `{path}` and HTTP+SSE at
`{path}/sse`, for clients that only speak the older protocol. `start()` returns `Left` with the exception when the
server cannot start, and `stop()` shuts it down:

```scala
import org.llm4s.mcp.{ MCPServer, MCPServerOptions, MCPToolAnnotations }
import org.llm4s.security.Secret

val options = MCPServerOptions(
  port = 8080,
  path = "/mcp",
  name = "orders",
  version = "1.0.0",
  apiKey = Some(Secret("change-me")) // load it from your secret store
)

// Advertise hints for the tools that only read; a tool without an entry is listed without annotations
val annotations = Map("get_order" -> MCPToolAnnotations(readOnlyHint = Some(true)))

// The JSON Schema of the structuredContent a tool returns; an object result is always sent as structuredContent
val outputSchemas = Map("get_order" -> ujson.read("""{"type":"object","required":["id","status"]}"""))

val server = new MCPServer(options, myTools, annotations, outputSchemas)
server.start() match {
  case Right(())   => println(s"MCP server listening on port ${server.boundPort}")
  case Left(error) => println(s"MCP server did not start: ${error.getMessage}")
}
```

`MCPServer.fromRegistry(options, registry)` serves a `ToolRegistry`'s tools instead, and lists the annotations that
state the `ToolHints` the registry reports for each one (`BuiltinTools.registry` reports them for the built-in tools).

What the options control:

- **Authentication.** With `apiKey` set, every request must carry `Authorization: Bearer <key>`, and one without it
  is answered 401. Without a key the server logs a development-only warning.
- **Binding.** The server binds `127.0.0.1` by default. `start()` refuses to bind any other `host`, such as
  `0.0.0.0`, unless `apiKey` is set, so an unauthenticated server is never exposed to the network.
- **DNS rebinding.** A server bound to a loopback host answers 403 to a request whose `Host` is not a loopback name
  (`localhost`, `127.0.0.1`, `[::1]`) or one of `allowedHosts`. Any server answers 403 to a request whose `Origin` is
  present and neither loopback nor one of `allowedOrigins`; a request with no `Origin` (not from a browser) is not
  affected.
- **Sessions.** A Streamable HTTP session expires after `sessionIdleTimeout` (30 minutes) unused, and at most
  `maxSessions` (1,000) are kept, the one unused longest giving way to a new one. A client whose session is gone is
  answered 404 and starts a new one.
- **Instructions.** `instructions` is sent in the `initialize` result. It tells the client's model how to use the server
  as a whole, for example which tool to call first. `MCPStdioServer` takes it too.

[`DemonstrationMCPServer`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/mcp/DemonstrationMCPServer.scala)
serves two tools with annotations on `localhost`, and
[`AuthenticatedMCPServerSample`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/mcp/AuthenticatedMCPServerSample.scala)
adds a bearer key, with the configuration for Claude Desktop, Cursor and VS Code in its Scaladoc.

### Over stdio

Desktop clients such as Claude Desktop launch an MCP server as a subprocess and talk to it over its standard input
and output. `MCPStdioServer` serves your tools that way: give the client the command that runs your `main`.

```scala
import org.llm4s.mcp.MCPStdioServer

object OrdersServer {
  def main(args: Array[String]): Unit =
    MCPStdioServer("orders", "1.0.0", myTools).serve() // returns when the client closes stdin
}
```

Each line on standard input is one JSON-RPC message and each reply one line on standard output. While `serve()` runs,
`System.out` and Scala's `Console` write to standard error, so a stray `println` cannot corrupt the stream; configure your logging to write
to standard error or a file too. A `notifications/cancelled` interrupts the call it names. When standard input ends
the session is over: the calls still running are cancelled, and `serve()` returns once they finish (or after `drain`,
5 seconds). There is no authentication: only the client that started the process can reach it.
`MCPStdioServer.fromRegistry` takes a `ToolRegistry`, as `MCPServer.fromRegistry` does.

### Resources and prompts

A server can offer *resources*, data a client reads by URI, and *prompts*, messages it fills in for the client:

```scala
import org.llm4s.llmconnect.model.UserMessage
import org.llm4s.mcp.*
import org.llm4s.toolapi.ToolFunction
import org.llm4s.types.Result

// readPolicy is your own code, run for each read
def supportServer(options: MCPServerOptions, tools: Seq[ToolFunction[?]], readPolicy: () => Result[String]): MCPServer = {
  val policy = MCPServedResource(
    MCPResource("policy://refunds", "Refund policy").withMimeType("text/markdown"),
    () => readPolicy().map(text => Seq(MCPResourceContents.Text("policy://refunds", text).withMimeType("text/markdown")))
  )

  val reply = MCPServedPrompt(
    MCPPrompt("reply_to_customer").withArguments(Seq(MCPPromptArgument("message").withRequired(true))),
    arguments => Right(MCPPromptResult(Seq(UserMessage(s"Draft a reply to this customer:\n${arguments("message")}"))))
  )

  new MCPServer(options, tools, resources = Seq(policy), prompts = Seq(reply))
}
```

`MCPServer.fromRegistry` and both `MCPStdioServer` factories take them too. In an [`MCPHttpHandler`](#inside-an-http-server-you-already-have),
override `resources` and `prompts` of your `MCPAccess`, which gives each caller its own.

- A client can read only the URIs you list. The server has no templates, so list each resource. An unknown URI is answered
  with the specification's code, -32002, and an unknown prompt or a missing required argument with -32602.
- A `Left` from your code is answered as an error, and the client is sent its message. Leave out what it should not see.
  Of an exception it is told only that the request failed.
- A prompt's user messages hold text, and images or audio with their bytes. A prompt with anything else is answered as an
  error: a document, media by URL, a system message or a tool call.
- A client can cancel a read or a prompt as it can a tool call: your code is interrupted.
- A server without resources or prompts does not advertise them. It sends no notice when they change, so a client lists
  them again to see.

### Inside an HTTP server you already have

`MCPServer` opens a port of its own, and has one key and one list of tools. Use `MCPHttpHandler` when your application
already has an HTTP server, or when each caller has its own token and tools. It opens no port: you mount it as a route,
and an `MCPAccess` says who is calling and what that caller gets.

```scala
import org.llm4s.mcp.{ MCPAccess, MCPHandlerOptions, MCPHttpHandler, MCPHttpRequest, MCPHttpResponse, MCPServedTool }
import org.llm4s.toolapi.ToolFunction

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
```

- **Threads.** `handle` returns when the tool, read or prompt does, so call it on a thread that may block.
- **Callers.** Two requests come from the same caller when their `C` values (`Project` here) are equal. So use a stable id
  and never the token: a caller that gets a new token would lose its session. A session belongs to the caller that
  opened it: any other caller gets a 404 for it, and can't cancel its calls. A tool the caller was not given is answered
  as an unknown tool.
- **`Host` is not checked by default,** because the handler can't know the names it is served under. Set `allowedHosts` to
  the host names you serve, as above. It protects against DNS rebinding, where a web page points a name of its own at your
  server's address and so passes the browser's same-origin check. A request for any other name is answered 403; loopback
  names are always allowed.
- **`Origin`.** A browser request from an `Origin` that is neither loopback nor in `allowedOrigins` is answered 403. Pass
  `allowedOrigins = None` if your application already checks the origin.
- **401.** The answer has the header `WWW-Authenticate: Bearer`. If your clients have to find an authorization server, set
  `challenge` to add the URL of your protected resource metadata:
  `Bearer resource_metadata="https://api.example.com/.well-known/oauth-protected-resource"`.
- **Body size.** A body over 10 MiB is answered 413, but your HTTP server has read it by then. Set a limit there too.
- **Stopping.** `close()` ends the sessions and cancels the calls still running.

It speaks Streamable HTTP. The older HTTP+SSE transport is only in `MCPServer`.

## How failures surface

Every call that talks to a server returns a `Result`; none throws.

- **Connecting.** `initialize()` returns a `Left` when the server cannot be reached, refuses the handshake, or answers
  with a protocol version the client does not support (it accepts 2025-06-18, 2025-03-26 and 2024-11-05).
- **Listing tools.** `getTools()` returns a `Left` for any failure (a network error, a JSON-RPC error, a listing it
  cannot read), so a server that could not be reached is never mistaken for one with no tools (`Right(Seq.empty)`).
  In an `MCPToolRegistry` such a server contributes no tools, as above.
- **Calling a tool.** A tool that reports a failure (an MCP result with `isError: true`) is a `Left` carrying the
  server's text, as `Tool call failed: <text>`; so is a call the server did not answer in time. Through an agent it
  becomes a `ToolCallError.HandlerError`, which the model is shown so it can correct itself, as for a
  [local tool](custom-tools) (its section 4, "Returning a result or an error").
- **Lost sessions.** When a server answers 404 for the client's session (it expired, or the server restarted), or a
  stdio server's process has exited and been started again, the client runs the handshake again and retries the
  request once. Only those requests are retried, since the server never ran them; a request that failed in any other
  way may have run, and is never sent twice. If that handshake fails, so does the call; the next one runs the
  handshake again before it is sent.
- **Interrupts.** An interrupted `initialize()` or `getTools()` returns `Left(CancelledError)`, and an interrupted
  tool call is reported as `ToolCallError.Cancelled`, never as a failed tool. Either way the interrupt flag stays set.
- **Giving up on a call.** When a request times out or its thread is interrupted, the client sends the server
  `notifications/cancelled` for it, on every transport, so the server can stop the tool instead of running it to the
  end for no one. llm4s's own `MCPServer` interrupts the call. The handshake is never cancelled.

## Safety

An MCP server's tools run with that server's privileges, not your application's: a file-system server reads what its
process can read, and a remote server does whatever its operator allows. Connect only to servers you would trust with
the same access as your own code, pin the version of any server you start with `npx` or `uvx`, keep
`trustAnnotations` off for servers you do not control, and put an approval middleware in front of tools that change
things. Text a tool returns goes to the model like any other input, so a server can attempt a prompt injection through
it; the [guardrails](agents/guardrails) apply to your users' input and the model's answers.

## Samples

| Sample | What it shows |
|--------|---------------|
| [`MCPAgentExample`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/agent/MCPAgentExample.scala) | An agent with a local tool and a server's tools |
| [`MCPToolExample`](/examples/#mcp-tool) | Calling local and server tools through one registry, without an agent |
| [`DemonstrationMCPServer`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/mcp/DemonstrationMCPServer.scala) | An `MCPServer` with two annotated tools, for the client samples to call |
| [`AuthenticatedMCPServerSample`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/mcp/AuthenticatedMCPServerSample.scala) | A server with a bearer key, and the client configuration for Claude Desktop, Cursor and VS Code |
| [`PlaywrightExample`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/mcp/PlaywrightExample.scala) | A stdio server: the Playwright browser tools, started with `npx` |
