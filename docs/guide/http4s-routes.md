---
layout: page
title: http4s Routes
description: "Mount a chat endpoint over http4s: llm4s-http4s serves a completion as JSON and a streamed one as server-sent events, with the status and Retry-After of every LLMError."
search_title: "Serve an LLM4S agent over http4s routes"
parent: Frameworks and Runtimes
nav_order: 507
grand_parent: User Guide
type: guide
module: llm4s-http4s
since: 1.2.0
---

# http4s routes
{: .no_toc }

A Typelevel service already has its http4s stack: a server, middleware, its own routes and its own tests. `llm4s-http4s`
adds the two chat endpoints the reference app used to carry as `HttpRoutes[IO]`, so a service mounts them instead of
copying them ([#4517](https://github.com/llm4s/llm4s/issues/4517)).

1. TOC
{:toc}

---

## Add the module

```scala
libraryDependencies += "org.llm4s" %% "llm4s-http4s" % llm4sVersion // same version as llm4s-core
```

It depends on `llm4s-core`, `llm4s-agent` and `llm4s-effect`, and brings http4s DSL, cats-effect and fs2.

## Mount the routes

`ChatRoutes` takes an `AgentIO[IO]` - an agent over your client - and gives you `HttpRoutes[IO]`:

```scala
import cats.effect.IO
import cats.effect.unsafe.implicits.global
import org.llm4s.effect.cats.LLMClientIO
import org.llm4s.http4s.ChatRoutes
import org.http4s.implicits.*

val llm    = LLMClientIO[IO](client)                  // client: any org.llm4s.llmconnect.LLMClient
val agent  = llm.agent("chat")(_.withStreaming()).unsafeRunSync()

val httpApp = new ChatRoutes(agent).routes.orNotFound  // mount it under any prefix you like
```

`POST /chat` answers one turn as `{"threadId", "status", "answer"}`, or the mapped error status.

`POST /chat/stream` runs the turn as `AgentIO.stream` and answers `text/event-stream`: `delta` events as the answer is
generated, `tool_call` events, then one `done` with the `/chat` body, or one `error` carrying the status the error maps
to. A comment is sent every `heartbeat` (15 seconds by default) so a proxy does not close a quiet stream, and a client
that has gone away cancels the run.

Both take `{"message": "..."}`; a body that is not JSON, has no `message`, or has a blank one is a `400` without calling
the model. A body over `maxBodyBytes` (one megabyte by default) is a `413`.

Every request starts a new thread: `/chat` and `/chat/stream` do not remember the last one, so a client that wants a
conversation carries the thread id and continues it with its own agent.

Those threads accumulate. The agent's default runtime keeps them in memory, and a thread stays there until
`agent.forget(threadId)` removes it ([Threads and Results](agents/runs-and-results#threads-and-results)): `AgentIO.run`
forgets only a turn that failed or was cancelled, and `AgentIO.stream` forgets none. The routes never forget, so a
service that keeps running grows with every request. Do not put them in a long-running service as they are. Build the
agent on a runtime with a store and a retention policy you control, and forget a thread once its conversation is over.

Only a body the routes could not read keeps its own text, because that text is about what the caller sent. Anything
that comes out of a run - a provider's refusal of the request, a provider that refused the server's credentials, a
connection that failed - reaches the caller as a fixed sentence for its status, a `400` included, never as the
provider's own text; pass `onError` to `ChatRoutes` to log the error itself.

The routes have no authentication of their own, and none of the above is a substitute for it. Mount them behind your
application's own http4s middleware, so the same authentication, authorisation and rate limiting that guard your other
routes guard these:

```scala
import cats.effect.IO
import org.http4s.HttpApp
import org.llm4s.effect.cats.AgentIO
import org.llm4s.http4s.ChatRoutes

// your application's own authentication, authorisation and rate limiting
def authMiddleware(app: HttpApp[IO]): HttpApp[IO] = ???

val agent: AgentIO[IO] = ???   // the agent of the block above

val guarded: HttpApp[IO] = authMiddleware(new ChatRoutes(agent).routes.orNotFound)
```

## Errors

`HttpErrors.of(error)` is what the routes use, and you can use it in your own routes: `400` for a request the caller
must change, `429` with `Retry-After` for a provider rate limit, `504` for a timeout, `502` for refused credentials or
anything unexpected, `500` for a misconfigured server, and `503` for anything retryable. The body is
`{"error": {"type", "message", "retryable"}}`. The agent runtime's `GraphError` wrappers are unwrapped first, so the
status follows the cause rather than the wrapper.

`HttpFailure` also records where the error came from, and that decides the `message`. `HttpErrors.forRequest(error)`
is a failure the routes raised while reading the request: its own text is sent, because it is about what the caller
sent. `HttpErrors.of(error)` is a failure that came out of a run, and its `message` is a fixed sentence for the
status whatever the error says.

## Test it without a server

The routes are an `HttpRoutes[IO]`, so a test runs them in memory against a scripted client, with no server and no API
key:

```scala
import cats.effect.IO
import cats.effect.unsafe.implicits.global
import org.http4s.{ Method, Request, Uri }
import org.http4s.implicits.*
import org.llm4s.effect.cats.LLMClientIO
import org.llm4s.http4s.ChatRoutes
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }

val agent = LLMClientIO[IO](ScriptedLLMClient.always(Reply.text("Hello")))
  .agent("chat")(_.withStreaming())
  .unsafeRunSync()

val response = new ChatRoutes(agent).routes.orNotFound
  .run(Request[IO](Method.POST, Uri.unsafeFromString("/chat")).withEntity("""{"message": "hi"}"""))
  .unsafeRunSync()
```

`llm4s-testkit` is the module that provides `ScriptedLLMClient`; it is a test dependency.
