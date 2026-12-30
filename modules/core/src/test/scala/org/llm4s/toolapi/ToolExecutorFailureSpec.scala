package org.llm4s.toolapi

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.io.IOException
import scala.concurrent.{ Await, ExecutionContext }
import scala.concurrent.duration._

/** Verifies [[ToolExecutor]] preserves registry exceptions and cancellations with and without timeouts (#4456). */
class ToolExecutorFailureSpec extends AnyFlatSpec with Matchers {

  import ToolExecutorFailureSpec._

  implicit private val ec: ExecutionContext = ExecutionContext.global

  private val okRequest   = ToolCallRequest("ok", ujson.Obj())
  private val failRequest = ToolCallRequest("fail", ujson.Obj())

  private val timedConfig = ToolExecutionConfig.default.withTimeout(5.seconds)

  private def assertIOError(result: Either[ToolCallError, ujson.Value]): Unit =
    result match {
      case Left(err @ ToolCallError.ExecutionError("fail", cause)) =>
        cause shouldBe a[IOException]
        cause.getMessage shouldBe "down"
        ToolCallErrorJson.toJson(err)("exceptionType").str shouldBe "IOException"
        ()
      case other =>
        fail(s"Expected Left(ExecutionError(\"fail\", IOException)), got $other")
    }

  "ToolExecutor.execute" should "return ExecutionError without throwing when no timeout is set" in {
    val registry = new ThrowingRegistry(() => throw new IOException("down"))
    assertIOError(ToolExecutor.execute(registry, failRequest, ToolExecutionConfig.default))
    assertIOError(ToolExecutor.execute(registry, failRequest, timedConfig))
  }

  it should "convert direct and wrapped InterruptedException into Cancelled with interrupt flag restored" in {
    val direct = new ThrowingRegistry(() => throw new InterruptedException("stop"))
    try {
      ToolExecutor.execute(direct, failRequest, ToolExecutionConfig.default) shouldBe Left(
        ToolCallError.Cancelled("fail")
      )
      Thread.currentThread().isInterrupted shouldBe true
    } finally Thread.interrupted(): Unit

    val wrapped = new ThrowingRegistry(() => throw new RuntimeException("wrapped", new InterruptedException("stop")))
    try {
      ToolExecutor.execute(wrapped, failRequest, ToolExecutionConfig.default) shouldBe Left(
        ToolCallError.Cancelled("fail")
      )
      Thread.currentThread().isInterrupted shouldBe true
    } finally Thread.interrupted(): Unit

    val flagged = new ThrowingRegistry(() => {
      Thread.currentThread().interrupt()
      Right(ujson.Str("ignored"))
    })
    try {
      ToolExecutor.execute(flagged, failRequest, ToolExecutionConfig.default) shouldBe Left(
        ToolCallError.Cancelled("fail")
      )
      Thread.currentThread().isInterrupted shouldBe true
    } finally Thread.interrupted(): Unit
  }

  "ToolExecutor.executeAsync" should "complete successfully with ExecutionError when a registry throws" in {
    val registry = new ThrowingRegistry(() => throw new IOException("down"))
    assertIOError(
      Await.result(ToolExecutor.executeAsync(registry, failRequest, ToolExecutionConfig.default), 10.seconds)
    )
    assertIOError(Await.result(ToolExecutor.executeAsync(registry, failRequest, timedConfig), 10.seconds))
  }

  "ToolExecutor.executeAll" should "isolate registry failures under every strategy and keep IOException" in {
    val registry = new ThrowingRegistry(() => throw new IOException("down"))
    val strategies = Seq(
      ToolExecutionStrategy.Sequential,
      ToolExecutionStrategy.Parallel,
      ToolExecutionStrategy.parallelWithLimit(2).fold(err => fail(err.formatted), identity)
    )
    val configs = Seq(ToolExecutionConfig.default, timedConfig)

    for {
      strategy <- strategies
      config   <- configs
    } {
      val results = Await.result(
        ToolExecutor.executeAll(registry, Seq(okRequest, failRequest, okRequest), strategy, config),
        10.seconds
      )
      results should have size 3
      results(0) shouldBe Right(ujson.Str("ok"))
      assertIOError(results(1))
      results(2) shouldBe Right(ujson.Str("ok"))
    }
  }
}

object ToolExecutorFailureSpec {

  /** Hand-written registry simulating a remote backend whose `execute` throws or succeeds by tool name. */
  final class ThrowingRegistry(onFail: () => Either[ToolCallError, ujson.Value]) extends ToolRegistry {
    def tools: Seq[ToolFunction[_]] = Seq.empty

    def execute(request: ToolCallRequest): Either[ToolCallError, ujson.Value] =
      request.functionName match {
        case "ok"   => Right(ujson.Str("ok"))
        case "fail" => onFail()
        case other  => Left(ToolCallError.UnknownFunction(other, Seq("ok", "fail")))
      }
  }
}
