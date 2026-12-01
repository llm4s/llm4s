package org.llm4s.trace

import cats.Id
import org.llm4s.security.{ KnownSecrets, Secret }
import org.llm4s.trace.store.InMemoryTraceStore
import org.llm4s.types.Result
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import scala.collection.mutable.ArrayBuffer

/** Layer A over traces (#1965): no registered credential reaches Langfuse or a trace store, from any event field. */
class LangfuseTraceScrubbingSpec extends AnyWordSpec with Matchers {
  import TraceLeakFixtures.*

  /** Langfuse built directly, as an application may, capturing each export request instead of posting it. */
  final private class Capturing
      extends LangfuseTracing(
        "http://langfuse.invalid",
        Secret("pk-lf-scrub-spec-public"),
        Secret("sk-lf-scrub-spec-secret"),
        "test",
        "1.0.0",
        "1.0.0"
      ) {
    val sent = ArrayBuffer.empty[String]
    override protected def sendBatch(request: ujson.Obj): Result[Unit] = {
      sent += request.render()
      Right(())
    }
  }

  "LangfuseTracing" should {
    embeddings.foreach { case (form, x) =>
      s"export no registered credential, $form, from any field of any event" in KnownSecrets.isolated {
        register()
        val tracing = new Capturing
        events(x).foreach { event =>
          tracing.traceEvent(event) shouldBe Right(())
          withClue(event.eventType)(leaks(tracing.sent.last) shouldBe empty)
        }
        tracing.sent.mkString should include("[REDACTED]")
      }
    }
  }

  "LangfuseTracing, given a provider or fields it joins" should {
    "export no provider id or usage key that is a credential, and no credential its own joins spell" in
      KnownSecrets.isolated {
        Secret(ProviderSecret)
        Joined.foreach(Secret(_))
        val tracing = new Capturing
        (providerEvents ++ joinedEvents).foreach(e => tracing.traceEvent(e) shouldBe Right(()))
        val sent = tracing.sent.mkString("\n")
        (sent should not).include(ProviderSecret)
        Joined.filter(sent.contains) shouldBe empty
      }
  }

  "TraceCollectorTracing, given a provider or fields it joins" should {
    "store no provider id or usage key that is a credential, and no credential its own joins spell" in
      KnownSecrets.isolated {
        Secret(ProviderSecret)
        Joined.foreach(Secret(_))
        val store     = InMemoryTraceStore()
        val collector = TraceCollectorTracing[Id](store).fold(e => fail(e.message), identity)
        (providerEvents ++ joinedEvents).foreach(e => collector.traceEvent(e) shouldBe Right(()))
        val stored = store.getSpans(collector.traceId).mkString("\n")
        (stored should not).include(ProviderSecret)
        Joined.filter(stored.contains) shouldBe empty
      }
  }

  "LangfuseTracing and TraceCollectorTracing" should {
    "export and store no credential an attribute name built from event data spells (#1965, Codex)" in
      KnownSecrets.isolated {
        Secret("stage_retrieval_ms")
        val event = TraceEvent.RAGOperationCompleted(
          "search",
          scala.concurrent.duration.Duration(5, "ms"),
          stageDurations = Map("retrieval" -> scala.concurrent.duration.Duration(3, "ms"))
        )
        val tracing = new Capturing
        tracing.traceEvent(event) shouldBe Right(())
        (tracing.sent.mkString should not).include("stage_retrieval_ms")
        val store     = InMemoryTraceStore()
        val collector = TraceCollectorTracing[Id](store).fold(e => fail(e.message), identity)
        collector.traceEvent(event) shouldBe Right(())
        (store.getSpans(collector.traceId).mkString should not).include("stage_retrieval_ms")
      }
  }

  "LangfuseTracing, given messages" should {
    "export no credential split across text parts, or in a media URL or a tool call id" in KnownSecrets.isolated {
      registerDerived()
      val tracing = new Capturing
      derivedEvents.foreach(e => tracing.traceEvent(e) shouldBe Right(()))
      val sent = tracing.sent.mkString("\n")
      sent should include("REDACTED")
      derivedLeaks(sent) shouldBe empty
    }
  }

  "TraceCollectorTracing" should {
    "store custom event data whose number spells a credential, as an object, without throwing (#1965, Codex)" in
      KnownSecrets.isolated {
        Secret("1234567890")
        val store     = InMemoryTraceStore()
        val collector = TraceCollectorTracing[Id](store).fold(e => fail(e.message), identity)
        collector.traceEvent(TraceEvent.CustomEvent("numeric", ujson.Obj("value" -> ujson.Num(1234567890)))) shouldBe
          Right(())
        collector.traceEvent(TraceEvent.CustomEvent("listed", ujson.Arr(ujson.Num(1234567890)))) shouldBe Right(())
        val stored = store.getSpans(collector.traceId).mkString("\n")
        stored should include("[REDACTED]")
        (stored should not).include("1234567890")
        (stored should not).include("1.23456789E9")
      }

    embeddings.foreach { case (form, x) =>
      s"store no registered credential, $form, from any field of any event" in KnownSecrets.isolated {
        register()
        val store     = InMemoryTraceStore()
        val collector = TraceCollectorTracing[Id](store).fold(e => fail(e.message), identity)
        events(x).foreach(e => collector.traceEvent(e) shouldBe Right(()))
        val stored = store.getSpans(collector.traceId)
        stored should have size events(x).size.toLong
        leaks(stored.mkString("\n")) shouldBe empty
      }
    }
  }
}
