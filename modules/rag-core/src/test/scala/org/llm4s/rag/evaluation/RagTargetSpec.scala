package org.llm4s.rag.evaluation

import org.llm4s.error.{ CancelledError, NetworkError }
import org.llm4s.eval.dataset.ExampleId
import org.llm4s.eval.{ CaseContext, TargetOutput }
import org.llm4s.rag.{ RAGAnswerResult, RAGSearchResult }
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.{ CountDownLatch, TimeUnit }

/**
 * `RagTarget` and `RagOutput` (docs/design/llm4s-eval.md, "Targets"). Invariant 2: a pipeline that fails, is cut short
 * or returns no answer is a target error, never an empty output a scorer then scores.
 */
class RagTargetSpec extends AnyFlatSpec with Matchers with EitherValues {

  private def context = CaseContext(ExampleId("q1"))

  private def target(pipeline: String => Result[RagOutput]) = RagTarget.of("rag", "1")(pipeline)

  "RagTarget.of" should "return the pipeline's answer and contexts" in {
    val out = target(q => Right(RagOutput(s"answer to $q", Seq("c1", "c2")))).run("q", context).value
    out.value shouldBe RagOutput("answer to q", Seq("c1", "c2"))
    out.models shouldBe Set.empty
  }

  it should "keep an output whose pipeline retrieved nothing: no context is a result, not an error" in {
    target(_ => Right(RagOutput("I could not find it.", Seq.empty))).run("q", context).value.value.contexts shouldBe
      Seq.empty
  }

  it should "make the pipeline's Left the case's error" in {
    target(_ => Left(NetworkError("the vector store is down", None, "test")))
      .run("q", context)
      .left
      .value
      .message should include(
      "the vector store is down"
    )
  }

  it should "make a pipeline that throws the case's error, not an exception" in {
    target(_ => throw new IllegalStateException("boom")).run("q", context).left.value.message should include("boom")
  }

  it should "make an empty, blank or null answer the case's error, not an empty output" in {
    target(_ => Right(RagOutput("", Seq("c")))).run("q", context).isLeft shouldBe true
    target(_ => Right(RagOutput("  \n", Seq("c")))).run("q", context).isLeft shouldBe true
    target(_ => Right(RagOutput(null, Seq("c")))).run("q", context).isLeft shouldBe true
    target(_ => Right(null)).run("q", context).isLeft shouldBe true
  }

  it should "make null contexts, or a null context, the case's error" in {
    target(_ => Right(RagOutput("a", null))).run("q", context).isLeft shouldBe true
    target(_ => Right(RagOutput("a", Seq("c", null)))).run("q", context).isLeft shouldBe true
  }

  it should "refuse an empty or blank question without calling the pipeline" in {
    val called = new java.util.concurrent.atomic.AtomicInteger
    val t = target { _ =>
      called.incrementAndGet(); Right(RagOutput("a", Seq.empty))
    }
    t.run("", context).isLeft shouldBe true
    t.run("   ", context).isLeft shouldBe true
    called.get shouldBe 0
  }

  // Invariant 4
  it should "return a CancelledError and keep the interrupt flag when the pipeline is interrupted" in {
    val started   = new CountDownLatch(1)
    val result    = new AtomicReference[Option[Result[TargetOutput[RagOutput]]]](None)
    val flagAfter = new AtomicReference[Option[Boolean]](None)
    val t = target { _ =>
      started.countDown()
      Thread.sleep(30000)
      Right(RagOutput("late", Seq.empty))
    }
    val worker = new Thread(() => {
      result.set(Some(t.run("q", context)))
      flagAfter.set(Some(Thread.currentThread().isInterrupted))
    })
    worker.start()
    started.await(10, TimeUnit.SECONDS) shouldBe true
    worker.interrupt()
    worker.join(10000)
    worker.isAlive shouldBe false
    result.get.get.left.value shouldBe a[CancelledError]
    flagAfter.get shouldBe Some(true)
  }

  it should "make a pipeline's Left while the thread is interrupted a CancelledError" in {
    val result = target { _ =>
      Thread.currentThread().interrupt()
      Left(NetworkError("socket closed", None, "test"))
    }.run("q", context)
    Thread.interrupted() shouldBe true
    result.left.value shouldBe a[CancelledError]
  }

  it should "be opaque: no prompt hash, a fingerprint of name and version, a cache key over name, version and input" in {
    val t = target(_ => Right(RagOutput("a", Seq.empty)))
    t.promptHash("q") shouldBe None
    t.fingerprint.name shouldBe "rag"
    t.fingerprint.version shouldBe "1"
    t.fingerprint.model shouldBe None
    t.cacheKey("q") shouldBe t.cacheKey("q")
    t.cacheKey("q") should not be t.cacheKey("r")
    t.cacheKey("q") should not be RagTarget.of("rag", "2")(_ => Right(RagOutput("a", Seq.empty))).cacheKey("q")
  }

  "RagOutput.from" should "take a RAG answer's text and its contexts' content, in rank order" in {
    val result = RAGAnswerResult(
      answer = "Paris.",
      question = "q",
      contexts = Seq(RAGSearchResult("1", "first", 0.9), RAGSearchResult("2", "second", 0.8))
    )
    RagOutput.from(result) shouldBe RagOutput("Paris.", Seq("first", "second"))
  }

  "RagOutput's ReadWriter" should "write {answer, contexts} and read it back" in {
    val out  = RagOutput("Paris.", Seq("a", "b"))
    val json = upickle.default.writeJs(out)
    json shouldBe ujson.Obj("answer" -> "Paris.", "contexts" -> ujson.Arr("a", "b"))
    upickle.default.read[RagOutput](json) shouldBe out
  }

  it should "refuse a value with a missing or mistyped field, so a damaged cache entry is a miss" in {
    an[Exception] should be thrownBy upickle.default.read[RagOutput](ujson.Obj("contexts" -> ujson.Arr()))
    an[Exception] should be thrownBy upickle.default.read[RagOutput](ujson.Obj("answer" -> "a"))
    an[Exception] should be thrownBy upickle.default.read[RagOutput](
      ujson.Obj("answer" -> "a", "contexts" -> ujson.Arr(1))
    )
    an[Exception] should be thrownBy upickle.default.read[RagOutput](ujson.Arr())
  }
}
