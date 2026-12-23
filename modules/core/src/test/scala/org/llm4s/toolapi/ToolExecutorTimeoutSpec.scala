package org.llm4s.toolapi

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import upickle.default._

import java.util.concurrent.{ CountDownLatch, TimeUnit }
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration._

/** Timeouts too small for `Thread.join`'s milliseconds (#4100). */
class ToolExecutorTimeoutSpec extends AnyFlatSpec with Matchers {

  /** A tool that counts its calls and then blocks until `release` opens, for at most five seconds. */
  private def blockingTool(calls: AtomicInteger, release: CountDownLatch) = {
    val schema = Schema
      .`object`[Map[String, Any]]("Test parameters")
      .withProperty(Schema.property("input", Schema.string("Input value")))

    ToolBuilder[String]("slow", "Blocks until released", schema)
      .withHandler { extractor =>
        calls.incrementAndGet(): Unit
        release.await(5, TimeUnit.SECONDS): Unit
        extractor.getString("input")
      }
      .build()
      .fold(error => fail(error.formatted), identity)
  }

  private val request = ToolCallRequest("slow", ujson.Obj("input" -> "x"))

  private def run(timeout: FiniteDuration, calls: AtomicInteger) = {
    val release = new CountDownLatch(1)
    val registry =
      ToolRegistry.of(Seq(blockingTool(calls, release))).fold(error => fail(error.formatted), identity)
    val result =
      ToolExecutor.execute(registry, request, ToolExecutionConfig.default.withTimeout(timeout))
    release.countDown()
    result
  }

  "ToolExecutor.execute" should "time out a tool that outlasts a sub-millisecond timeout" in {
    run(500.microseconds, new AtomicInteger(0)) shouldBe Left(ToolCallError.Timeout("slow", 500.microseconds))
  }

  it should "not start the tool when the timeout is zero or negative" in {
    val calls = new AtomicInteger(0)

    Seq(Duration.Zero, -1.millis).foreach { timeout =>
      run(timeout, calls) shouldBe Left(ToolCallError.Timeout("slow", timeout))
    }

    calls.get shouldBe 0
  }
}
