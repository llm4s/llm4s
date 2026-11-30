package org.llm4s.trace

import org.llm4s.llmconnect.model.*
import org.llm4s.security.Secret
import org.llm4s.types.ProviderModelTypes.ModelName

import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Base64
import scala.concurrent.duration.*

/**
 * A registered credential embedded in every string field of every kind of [[TraceEvent]], in each encoding layer A
 * promises to catch (#1965): raw, JSON-escaped, URL-encoded, and as the base64 of a Basic credential. Each backend's
 * spec traces [[events]] for each of [[embeddings]] and checks its exported output with [[leaks]]. Call
 * [[register]] inside `KnownSecrets.isolated`.
 */
object TraceLeakFixtures {

  /** A value no heuristic recognises, with characters each encoding changes: only the registry can catch it. */
  private val Marker     = "Zq8core41f0c2"
  val Credential: String = s"""$Marker"q\\b/s+p a&x"""

  private val BasicUser     = "trace-user"
  private val BasicPassword = "Pw9basicSecret77"
  val BasicBase64: String =
    Base64.getEncoder.encodeToString(s"$BasicUser:$BasicPassword".getBytes(StandardCharsets.UTF_8))

  /** Registers the credential and the Basic credential, as a client holding them would. */
  def register(): Unit = {
    Secret(Credential)
    Secret.basic(BasicUser, BasicPassword): Unit
  }

  /** Each form the credential reaches a trace in, by name. */
  val embeddings: Seq[(String, String)] = Seq(
    "raw"          -> Credential,
    "JSON-escaped" -> ujson.Str(Credential).render().drop(1).dropRight(1),
    "URL-encoded"  -> URLEncoder.encode(Credential, StandardCharsets.UTF_8),
    "Basic base64" -> BasicBase64
  )

  /** What of the credentials `output` still holds; empty when nothing leaked. */
  def leaks(output: String): Seq[String] =
    Seq(Marker, BasicBase64, BasicPassword).filter(output.contains)

  /** Messages carrying `x` in their text, a tool call's name and arguments, and a tool result. */
  def messages(x: String): Seq[Message] = Seq(
    SystemMessage(s"system $x"),
    UserMessage(s"user $x"),
    AssistantMessage(s"assistant $x", Seq(ToolCall(ToolCallId("call-1"), s"tool-$x", ujson.Obj("q" -> s"look up $x")))),
    ToolMessage(s"result $x", ToolCallId("call-1"))
  )

  /** A cause chain whose every message carries `x`. */
  def cause(x: String): Throwable = {
    val inner = new IllegalStateException(s"inner $x")
    val outer = new RuntimeException(s"outer $x", inner)
    outer.addSuppressed(new IllegalArgumentException(s"suppressed $x"))
    outer
  }

  /** One event of each kind with a string field, `x` in every string field it has. */
  def events(x: String): Seq[TraceEvent] = Seq(
    TraceEvent.CompletionReceived(
      id = s"id-$x",
      model = ModelName(s"model-$x"),
      toolCalls = 1,
      content = s"content $x",
      serverAddress = Some(s"host-$x"),
      responseModel = Some(ModelName(s"response-model-$x")),
      finishReasons = Seq(s"finish-$x"),
      input = messages(x),
      servedTier = Some(ServiceTier.Other(s"tier-$x"))
    ),
    TraceEvent.ToolExecuted(s"tool-$x", s"input $x", s"output $x", 3.millis, success = false),
    TraceEvent.ErrorOccurred(
      s"message $x",
      s"type-$x",
      s"context $x",
      cause = Some(cause(x)),
      operation = Some(s"chat-$x"),
      model = Some(ModelName(s"model-$x"))
    ),
    TraceEvent.ErrorOccurred(s"failed call $x", "RateLimitError", s"context $x", operation = Some("chat")),
    TraceEvent.TokenUsageRecorded(TokenUsage(1, 2, 3), ModelName(s"model-$x"), s"operation-$x"),
    TraceEvent.AgentRunEnded(
      s"thread-$x",
      s"run-$x",
      s"agent-$x",
      TraceEvent.RunStatus.Failed,
      messages(x),
      UsageSummary(),
      parentThreadId = Some(s"parent-thread-$x"),
      parentRunId = Some(s"parent-run-$x"),
      userId = Some(s"user-$x"),
      blockedBy = Some(s"guard-$x"),
      activeAgent = Some(s"active-$x")
    ),
    TraceEvent.CustomEvent(
      s"custom-$x",
      ujson.Obj(s"key-$x" -> ujson.Obj("nested" -> ujson.Arr(s"deep $x")), "plain" -> s"value $x")
    ),
    TraceEvent.EmbeddingUsageRecorded(EmbeddingUsage(1, 1), ModelName(s"model-$x"), s"operation-$x", 1),
    TraceEvent.CostRecorded(0.5, ModelName(s"model-$x"), s"operation-$x", 3, s"cost-$x"),
    TraceEvent.RAGOperationCompleted(s"operation-$x", 4.millis, stageDurations = Map(s"stage-$x" -> 1.milli)),
    TraceEvent.ImageGenerationCompleted(
      ModelName(s"model-$x"),
      s"operation-$x",
      1,
      s"size-$x",
      s"quality-$x",
      5.millis,
      success = false,
      errorMessage = Some(s"error $x")
    )
  )

  /** A multi-line credential, which a message can hold split across two text parts (#1965, Codex). */
  val MultiLine: String = "first-secret-line\nsecond-secret-line"

  /** A credential in a media URL's path: masked, the URL no longer parses, so the message cannot be rebuilt. */
  val InPath: String = "Img9pathSecret77"

  /** Registers [[MultiLine]] and [[InPath]]. */
  def registerDerived(): Unit = {
    Secret(MultiLine)
    Secret(InPath): Unit
  }

  /** What of [[MultiLine]] and [[InPath]] `output` still holds, in any of the forms an exporter writes it. */
  def derivedLeaks(output: String): Seq[String] =
    Seq(MultiLine, ujson.Str(MultiLine).render().drop(1).dropRight(1), InPath).filter(output.contains)

  /**
   * Messages whose exported text, not any one field, holds a credential: [[MultiLine]] split across two text parts
   * (backends export the parts joined by newlines), and [[InPath]] in an image URL's path and in a tool result's id.
   */
  def derivedMessages: Seq[Message] = {
    val image = ContentPart
      .image(
        org.llm4s.media.MediaSource.Url(java.net.URI.create(s"https://e.com/$InPath/a.png")),
        org.llm4s.media.MediaType.Png
      )
      .fold(e => throw new IllegalStateException(e.message), identity)
    Seq(
      UserMessage(Vector(ContentPart.Text("first-secret-line"), ContentPart.Text("second-secret-line"))),
      AssistantMessage(None, Seq(ToolCall(ToolCallId(s"call-$InPath"), "look", ujson.Obj("q" -> "x")))),
      ToolMessage(Vector(ContentPart.Text("see image"), image), ToolCallId(s"call-$InPath")),
      UserMessage(Vector(ContentPart.Text("first-secret-line"), image, ContentPart.Text("second-secret-line")))
    )
  }

  /** The events that carry messages, carrying [[derivedMessages]], with content as the joined parts. */
  def derivedEvents: Seq[TraceEvent] = Seq(
    TraceEvent.CompletionReceived(
      "id",
      ModelName("model"),
      0,
      "first-secret-line\nsecond-secret-line",
      input = derivedMessages
    ),
    TraceEvent.AgentRunEnded(
      "thread",
      "run",
      "agent",
      TraceEvent.RunStatus.Completed,
      derivedMessages :+ AssistantMessage("first-secret-line\nsecond-secret-line"),
      UsageSummary()
    )
  )

  /** A provider id a credential is registered as: `ProviderId` is an open, lower-cased string. */
  val ProviderSecret: String = "prov-secret-77"

  /** Each event that names a provider naming [[ProviderSecret]], and a run whose usage is keyed by it as a model. */
  def providerEvents: Seq[TraceEvent] = {
    val p = Some(org.llm4s.types.ProviderModelTypes.ProviderId(ProviderSecret))
    Seq(
      TraceEvent.CompletionReceived("id", ModelName("m"), 0, "", provider = p),
      TraceEvent.ErrorOccurred("failed", "E", "ctx", operation = Some("chat"), provider = p),
      TraceEvent.AgentRunEnded(
        "thread",
        "run",
        "agent",
        TraceEvent.RunStatus.Completed,
        Seq.empty,
        UsageSummary().add(ModelName(ProviderSecret), TokenUsage(1, 1, 2), None),
        provider = p
      ),
      TraceEvent.EmbeddingUsageRecorded(EmbeddingUsage(1, 1), ModelName("m"), "query", 1, provider = p),
      TraceEvent.ImageGenerationCompleted(ModelName("m"), "generate", 1, "s", "q", 1.milli, provider = p)
    )
  }

  /** Credentials no single field holds, which a backend's own joins (a span name, a list of keys) would spell. */
  val Joined: Seq[String] = Seq("first-secret, second-secret", "chat gpt-joined-77")

  /** Events whose fields a backend joins into [[Joined]]. */
  def joinedEvents: Seq[TraceEvent] = Seq(
    TraceEvent.CustomEvent("keys", ujson.Obj("first-secret" -> 1, "second-secret" -> 2)),
    TraceEvent.CompletionReceived("id", ModelName("gpt-joined-77"), 0, "")
  )

  /** Everything `event` holds as text: its JSON, its messages as stored, and its cause chain printed in full. */
  def dump(event: TraceEvent): String = {
    val messages = event match {
      case e: TraceEvent.CompletionReceived => e.input
      case e: TraceEvent.AgentRunEnded      => e.messages
      case _                                => Seq.empty
    }
    val cause = event match {
      case e: TraceEvent.ErrorOccurred =>
        e.cause.fold("") { t =>
          val out = new java.io.StringWriter
          t.printStackTrace(new java.io.PrintWriter(out))
          s"${t.getMessage} $out"
        }
      case _ => ""
    }
    Seq(event.toJson.render(), upickle.default.write(messages), messages.map(_.content).mkString("\n"), cause)
      .mkString("\n")
  }
}
