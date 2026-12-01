package org.llm4s.portable

import org.llm4s.error.CancelledError
import org.llm4s.toolapi.{ ToolCallRequest, ToolRegistry }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * Links on the JVM and Scala Native, not on Scala.js 1.22, whose javalib has no
 * `java.nio.channels.ClosedByInterruptException` (`CancelledError`, which `ToolRegistry` uses to classify an
 * interrupted tool).
 */
class NotJsProbeSpec extends AnyFlatSpec with Matchers {
  import Fixtures._

  "CancelledError.isCancellation" should "recognise an interruption" in {
    CancelledError.isCancellation(new InterruptedException()) shouldBe true
  }

  "ToolRegistry.execute" should "run a tool synchronously (it checks the thread's interrupt flag)" in {
    val registry = ToolRegistry.of(Seq(weatherTool)).fold(e => fail(e.message), identity)
    registry.execute(ToolCallRequest("get_weather", weatherCall.arguments)) shouldBe Right(ujson.Str("Sunny in Paris"))
  }
}
