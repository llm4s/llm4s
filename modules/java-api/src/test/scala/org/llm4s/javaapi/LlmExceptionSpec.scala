package org.llm4s.javaapi

import org.llm4s.agent.graph.{ GraphError, NodeId, StateKeyId, TaskId, ToolName }
import org.llm4s.error.{ LLMError, RateLimitError, ValidationError }
import org.llm4s.llmconnect.model.ToolCallId
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Duration
import java.util.{ Optional, OptionalInt }
import scala.concurrent.duration.*

class LlmExceptionSpec extends AnyFlatSpec with Matchers {

  private val error: LLMError = ValidationError("something went wrong", "field")

  // #3918: a provider failure inside an agent run arrives wrapped by the graph runtime
  private val rateLimited: LLMError =
    RateLimitError(ProviderId("openai"), 20.seconds).withHttpStatus(429).withRequestId("req-1")

  private val wrapped: Seq[(String, LLMError)] = Seq(
    "NodeFailed"        -> GraphError.NodeFailed(NodeId("model"), TaskId("t1"), rateLimited),
    "ToolFailed"        -> GraphError.ToolFailed(ToolName("search"), ToolCallId("c1"), rateLimited),
    "StateUpdateFailed" -> GraphError.StateUpdateFailed(StateKeyId("messages"), rateLimited),
    "nested" -> GraphError.NodeFailed(
      NodeId("tools"),
      TaskId("t2"),
      GraphError.ToolFailed(ToolName("search"), ToolCallId("c1"), rateLimited)
    )
  )

  "LlmException" should "expose the underlying LLMError" in {
    val ex = new LlmException(error)
    ex.error shouldBe error
  }

  it should "use the LLMError message as the exception message" in {
    val ex = new LlmException(error)
    ex.getMessage shouldBe error.message
  }

  it should "be a RuntimeException" in {
    val ex = new LlmException(error)
    ex shouldBe a[RuntimeException]
  }

  it should "be throwable and catchable" in {
    val caught = intercept[LlmException] {
      throw new LlmException(error)
    }
    caught.error shouldBe error
  }

  it should "read the kind, status, retry-after and request id of a graph error's root cause, not its retryability" in {
    wrapped.foreach { (name, graphError) =>
      withClue(name) {
        val ex = new LlmException(graphError)
        ex.getKind shouldBe LlmErrorKind.RATE_LIMIT
        ex.getRetryAfter shouldBe Optional.of(Duration.ofSeconds(20))
        ex.getStatusCode shouldBe OptionalInt.of(429)
        ex.getRequestId shouldBe Optional.of("req-1")
        // the runtime's answer: the thread is continued with `recover`, not by making the call again
        ex.isRetryable shouldBe false
      }
    }
  }

  it should "keep the graph error itself as `error`, and its message" in {
    wrapped.foreach { (name, graphError) =>
      withClue(name) {
        val ex = new LlmException(graphError)
        ex.error shouldBe graphError
        ex.getMessage shouldBe graphError.message
      }
    }
  }

  it should "read a graph error with no wrapped cause as itself" in {
    val ex = new LlmException(GraphError.SuperstepLimitExceeded(3))
    ex.getKind shouldBe LlmErrorKind.OTHER
    ex.isRetryable shouldBe false
    ex.getStatusCode shouldBe OptionalInt.empty()
  }
}
