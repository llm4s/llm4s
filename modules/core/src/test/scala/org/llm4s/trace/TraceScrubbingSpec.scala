package org.llm4s.trace

import org.llm4s.llmconnect.config.TracingSettings
import org.llm4s.security.KnownSecrets
import org.llm4s.trace.spi.{ TracingBackend, TracingBackends }
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import scala.collection.mutable.ArrayBuffer
import scala.concurrent.duration.Duration

/** Layer A over traces (#1965): no registered credential survives into any field of any event a tracer sees. */
class TraceScrubbingSpec
    extends AnyWordSpec
    with Matchers
    with EitherValues
    with org.scalatest.OptionValues
    with org.scalatest.LoneElement {
  import TraceLeakFixtures.*

  /** A third-party backend's tracer: records what it is handed, and scrubs nothing itself. */
  final private class Recording extends Tracing {
    val seen                                        = ArrayBuffer.empty[TraceEvent]
    def traceEvent(event: TraceEvent): Result[Unit] = { seen += event; Right(()) }
  }

  final private class RecordingBackend(tracer: Recording) extends TracingBackend {
    val mode: TracingMode                                  = TracingMode.Named("recording")
    def create(settings: TracingSettings): Result[Tracing] = Right(tracer)
  }

  "TraceScrubbing.event" should {

    embeddings.foreach { case (form, x) =>
      s"remove a registered credential, $form, from every string field of every event" in KnownSecrets.isolated {
        register()
        events(x).foreach { event =>
          withClue(event.eventType) {
            leaks(dump(event)) should not be empty
            leaks(dump(TraceScrubbing.event(event))) shouldBe empty
          }
        }
      }
    }

    "keep everything else: the text around a credential, and an unregistered value of the same shape" in
      KnownSecrets.isolated {
        register()
        val e = TraceScrubbing
          .event(TraceEvent.ToolExecuted("t", s"in $Credential out", "Zq8core41f0c3 stays", Duration.Zero, true))
          .asInstanceOf[TraceEvent.ToolExecuted]
        e.input shouldBe "in [REDACTED] out"
        e.output shouldBe "Zq8core41f0c3 stays"
      }

    "remove a credential from the text a backend derives from a message: joined parts, a media URL, a tool call id" in
      KnownSecrets.isolated {
        registerDerived()
        derivedEvents.foreach { event =>
          withClue(event.eventType) {
            derivedLeaks(dump(event)) should not be empty
            derivedLeaks(dump(TraceScrubbing.event(event))) shouldBe empty
          }
        }
        val run = TraceScrubbing.event(derivedEvents.last).asInstanceOf[TraceEvent.AgentRunEnded]
        run.messages.collect { case t: org.llm4s.llmconnect.model.ToolMessage => t.toolCallId.asString } shouldBe
          Seq("call-[REDACTED]")
        run.messages.head.content shouldBe "[REDACTED]"
      }

    "keep custom event data an object when a credential survives only in its rendering (#1965, Codex)" in
      KnownSecrets.isolated {
        org.llm4s.security.Secret("abcdkey\":\"efgh1234")
        org.llm4s.security.Secret("1234567890")
        val split = TraceScrubbing
          .event(TraceEvent.CustomEvent("split", ujson.Obj("abcdkey" -> "efgh1234")))
          .asInstanceOf[TraceEvent.CustomEvent]
        split.data.obj.keys.toSeq shouldBe Seq("redacted")
        (split.data.render() should not).include("efgh1234")
        val numeric = TraceScrubbing
          .event(TraceEvent.CustomEvent("numeric", ujson.Obj("value" -> ujson.Num(1234567890), "n" -> 7)))
          .asInstanceOf[TraceEvent.CustomEvent]
        numeric.data shouldBe ujson.Obj("value" -> "[REDACTED]", "n" -> 7)
      }

    "return the event itself when nothing is registered" in KnownSecrets.isolated {
      events(Credential).foreach(e => (TraceScrubbing.event(e) should be).theSameInstanceAs(e))
    }

    "keep a message, and an exception, that hold no credential as they are" in KnownSecrets.isolated {
      register()
      val event = TraceEvent.AgentRunEnded(
        "thread",
        "run",
        "agent",
        TraceEvent.RunStatus.Completed,
        messages("nothing secret"),
        org.llm4s.llmconnect.model.UsageSummary()
      )
      val scrubbed = TraceScrubbing.event(event).asInstanceOf[TraceEvent.AgentRunEnded]
      scrubbed.messages.zip(event.messages).foreach { case (a, b) => (a should be).theSameInstanceAs(b) }
      val cause = new RuntimeException("plain")
      (TraceScrubbing.throwable(cause) should be).theSameInstanceAs(cause)
    }

    "stand in for an exception that holds one, naming the original class and keeping its stack trace" in
      KnownSecrets.isolated {
        register()
        val original = cause(Credential)
        val standIn  = TraceScrubbing.throwable(original)
        standIn.toString should startWith("java.lang.RuntimeException: outer ")
        standIn.getStackTrace.toSeq shouldBe original.getStackTrace.toSeq
        standIn.getCause.toString should startWith("java.lang.IllegalStateException: inner ")
        (standIn.getSuppressed should have).length(1)
        leaks(standIn.toString + standIn.getCause.getMessage + standIn.getSuppressed.head.getMessage) shouldBe empty
      }

    "survive a cause cycle" in KnownSecrets.isolated {
      register()
      val a = new RuntimeException(s"a $Credential")
      val b = new RuntimeException(s"b $Credential", a)
      a.initCause(b)
      leaks(TraceScrubbing.throwable(a).getCause.getMessage) shouldBe empty
    }
  }

  "TraceScrubbing.event, given a provider" should {
    "scrub a provider id, and a usage summary's model keys, on every event that carries them" in
      KnownSecrets.isolated {
        org.llm4s.security.Secret(ProviderSecret)
        providerEvents.map(TraceScrubbing.event).foreach { e =>
          val provider = e match {
            case c: TraceEvent.CompletionReceived       => c.provider
            case c: TraceEvent.ErrorOccurred            => c.provider
            case c: TraceEvent.AgentRunEnded            => c.provider
            case c: TraceEvent.EmbeddingUsageRecorded   => c.provider
            case c: TraceEvent.ImageGenerationCompleted => c.provider
            case _                                      => None
          }
          withClue(e.eventType)(provider.map(_.asString) shouldBe Some("[redacted]"))
          e match {
            case run: TraceEvent.AgentRunEnded => run.usage.byModel.keys.map(_.asString) shouldBe Set("[REDACTED]")
            case _                             => ()
          }
        }
      }
  }

  "ConsoleTracing" should {
    "print no credential its own joins spell, such as a custom event's keys, without captureContent" in
      KnownSecrets.isolated {
        Joined.foreach(org.llm4s.security.Secret(_))
        val out     = new ByteArrayOutputStream()
        val tracing = new ConsoleTracing(captureContent = false)
        Console.withOut(out)(joinedEvents.foreach(e => tracing.traceEvent(e).value))
        val printed = out.toString(StandardCharsets.UTF_8)
        printed should include("Fields:")
        Joined.filter(printed.contains) shouldBe empty
      }

    embeddings.foreach { case (form, x) =>
      s"print no registered credential, $form, with captureContent" in KnownSecrets.isolated {
        register()
        val out     = new ByteArrayOutputStream()
        val tracing = new ConsoleTracing(captureContent = true)
        Console.withOut(out)(events(x).foreach(e => tracing.traceEvent(e).value))
        val printed = out.toString(StandardCharsets.UTF_8)
        printed should include("TOOL EXECUTED")
        leaks(printed) shouldBe empty
      }
    }
  }

  "Tracing.fromSettings" should {

    embeddings.foreach { case (form, x) =>
      s"hand a third-party backend no registered credential, $form" in KnownSecrets.isolated {
        register()
        val recording = new Recording
        val tracing = Tracing
          .fromSettings(
            TracingSettings(TracingMode.Named("recording")),
            TracingBackends.of(new RecordingBackend(recording))
          )
          .value
        events(x).foreach(e => tracing.traceEvent(e).value)
        // every route through the tracer's final methods too
        tracing.traceToolCall(s"tool $x", x, x, Duration.Zero, success = true).value
        tracing.traceError(cause(x), s"context $x").value
        tracing.traceEvent(s"named $x").value
        recording.seen should have size (events(x).size + 3).toLong
        recording.seen.foreach(e => withClue(e.eventType)(leaks(dump(e)) shouldBe empty))
      }
    }

    "hand a third-party backend completion options free of registered credentials (#1965, Codex)" in
      KnownSecrets.isolated {
        org.llm4s.security.Secret("opt-secret-4471")
        import org.llm4s.llmconnect.model.{ CompletionOptions, ResponseFormat, ServiceTier }
        import org.llm4s.toolapi.{ Schema, ToolBuilder }
        def tool(name: String, description: String, field: String) =
          ToolBuilder[String](
            name,
            description,
            Schema.`object`[Map[String, Any]]("params").withProperty(Schema.property("q", Schema.string(field)))
          ).withHandler(_ => Right("ok")).build().value
        val options = CompletionOptions()
          .withTools(
            Seq(
              tool("named-opt-secret-4471", "describes opt-secret-4471", "plain"),
              tool("schema_tool", "plain", "a field naming opt-secret-4471")
            )
          )
          .withResponseFormat(
            ResponseFormat.JsonSchema(ujson.Obj("description" -> "about opt-secret-4471"), "fmt-opt-secret-4471")
          )
          .withServiceTier(ServiceTier.Other("tier-opt-secret-4471"))
        val recording = new Recording
        val tracing = Tracing
          .fromSettings(
            TracingSettings(TracingMode.Named("recording")),
            TracingBackends.of(new RecordingBackend(recording))
          )
          .value
        tracing.traceEvent(TraceEvent.CompletionReceived("id", ModelName("m"), 0, "", options = Some(options))).value
        val seen = recording.seen.loneElement.asInstanceOf[TraceEvent.CompletionReceived].options.value
        // the first tool is rebuilt scrubbed; the second's typed schema holds the credential, so it is left out
        seen.tools.map(_.name) shouldBe Seq("named-[REDACTED]")
        seen.tools.head.description shouldBe "describes [REDACTED]"
        val rendered = Seq(
          seen.tools.map(_.toolDefinition(strict = false).render()).mkString,
          seen.responseFormat.toString,
          seen.serviceTier.toString
        ).mkString("\n")
        (rendered should not).include("opt-secret-4471")
      }

    "wrap a backend's tracer once, and never one of llm4s's own" in {
      val recording = new Recording
      val wrapped   = TraceScrubbing.wrap(recording)
      wrapped shouldBe a[TraceScrubbing.Scrubbed]
      (TraceScrubbing.wrap(wrapped) should be).theSameInstanceAs(wrapped)
      val console = new ConsoleTracing(captureContent = false)
      (TraceScrubbing.wrap(console) should be).theSameInstanceAs(console)
    }
  }
}
