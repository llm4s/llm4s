---
layout: page
title: ZIO HTTP Routes
description: "Mount a chat endpoint on ZIO HTTP: llm4s-zio-http serves a completion as JSON and a streamed one as server-sent events, with the status and Retry-After of each LLMError."
search_title: "Serve an LLM4S agent over ZIO HTTP routes"
parent: Frameworks and Runtimes
nav_order: 508
grand_parent: User Guide
type: guide
module: llm4s-zio-http
since: 1.2.0
cites_open_issues: [4518]
---

# ZIO HTTP routes
{: .no_toc }

A ZIO service already has its server, its layers and its tests. `llm4s-zio-http` adds the two chat endpoints the
reference app used to carry as `Routes[Any, Nothing]`, so a service mounts them instead of copying them
([#4518](https://github.com/llm4s/llm4s/issues/4518)).

1. TOC
{:toc}

---

## Add the module

```scala
libraryDependencies += "org.llm4s" %% "llm4s-zio-http" % llm4sVersion // same version as llm4s-core
```

It depends on `llm4s-core`, `llm4s-agent` and `llm4s-zio`, and brings ZIO HTTP's routes, with the Netty transport the
artifact comes with. It serves nothing by itself: you mount the routes on the server you already run.

## Mount the routes

`ChatRoutes` takes an `AgentZ` - an agent over your client, from `llm4s-zio` - and gives you `Routes[Any, Nothing]`:

```scala
import org.llm4s.zio.LLMClientZ
import org.llm4s.ziohttp.ChatRoutes
import zio.http.Server

for {
  chatAgent <- LLMClientZ(client).agent("chat")(_.withStreaming()) // client: any org.llm4s.llmconnect.LLMClient
  // `enableRequestStreaming`: without it the server refuses a body of about 100 KiB or more itself, before the
  // routes see it. Mount the routes under any prefix you like.
  _ <- Server
         .serve(new ChatRoutes(chatAgent).routes)
         .provide(Server.defaultWith(_.enableRequestStreaming))
} yield ()
```

`Server.serve` runs the server for as long as the effect does, so it belongs in the app's `run`. `Server.install`
only installs the routes and returns: a block that ends there closes the server again, and the next request gets
"connection refused".

`POST /chat` answers one turn as `{"threadId", "status", "answer"}`, or the mapped error status.

`POST /chat/stream` runs the turn as `AgentZ.stream` and answers `text/event-stream`: `delta` events as the answer is
generated, `tool_call` events, then one `done` with the `/chat` body, or one `error` carrying the status the error maps
to. A comment is sent every `heartbeat` (15 seconds by default) so a proxy does not close a quiet stream, and a client
that has gone away cancels the run.

Both take `{"message": "..."}`; a body that is not JSON, has no `message`, or has a blank one is a `400` without calling
the model. A body over `maxBodyBytes` (one megabyte by default) is a `413` with a `PayloadTooLarge` body. The server's
own limit applies first: with request streaming off, ZIO HTTP refuses a body of about 100 KiB or more before a route
sees it, as a `413` with no body at all, which is why the block above turns streaming on; with it on, the routes read
the body and answer that `413` themselves. An error that is not about the request itself - a provider that refused the
server's credentials, a connection that failed - reaches the caller as a fixed sentence for its status, never as the
provider's own text; pass `onError` to `ChatRoutes` to log the error itself.

The routes have no authentication of their own, and none of the above is a substitute for it. Mount them behind your
application's own middleware, so the same authentication, authorisation and rate limiting that guard your other routes
guard these:

```scala
import org.llm4s.zio.AgentZ
import org.llm4s.ziohttp.ChatRoutes
import zio.http.Routes

// your application's own authentication, authorisation and rate limiting
def authMiddleware(routes: Routes[Any, Nothing]): Routes[Any, Nothing] = ???

val agent: AgentZ = ???   // the agent of the block above

val guarded: Routes[Any, Nothing] = authMiddleware(new ChatRoutes(agent).routes)
```

## Conversations

Every request starts a new thread: `/chat` and `/chat/stream` do not remember the last one, so a client that wants a
conversation carries the thread id and continues it with its own agent. The runtime's default in-memory store keeps each
request's thread until [`agent.forget`](agents/runs-and-results) is called on it, so a service that does not call it
accumulates one thread per request: give the agent a store and a retention policy of your own.

## Errors

`HttpErrors.ofRun(error)` is what the routes use for an error a run raised, and you can use it in your own routes: `400`
for a request the caller must change, `429` with `Retry-After` for a provider rate limit, `504` for a timeout, `502` for
refused credentials or anything unexpected, `500` for a misconfigured server, and `503` for anything retryable. The
status is ZIO HTTP's `Status`, and the body is `{"error": {"type", "message", "retryable"}}`. The agent runtime's
`GraphError` wrappers are unwrapped first, so the status follows the cause rather than the wrapper. The error's own text
never reaches the caller, whatever its status; `HttpErrors.ofRequest(error)` is the one that answers in the error's own
words, for a body the routes themselves refused.

## Test it without a server

The routes are a `Routes[Any, Nothing]`, so a test runs them in memory against a scripted client, with no server and no
API key:

```scala
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }
import org.llm4s.zio.LLMClientZ
import org.llm4s.ziohttp.ChatRoutes
import zio.ZIO
import zio.http.{ Body, Request }

val scripted = ScriptedLLMClient.always(Reply.text("Hello"))

ZIO.scoped {
  for {
    chatAgent <- LLMClientZ(scripted).agent("chat")(_.withStreaming())
    response  <- new ChatRoutes(chatAgent).routes.runZIO(Request.post("/chat", Body.fromString("""{"message": "hi"}""")))
    answer    <- response.body.asString
  } yield answer
}
```

`llm4s-testkit` is the module that provides `ScriptedLLMClient`; it is a test dependency.

## What this module does not cover yet

The agent run with its own events (AG-UI) and resume are the next slice of
[#4518](https://github.com/llm4s/llm4s/issues/4518).
