package org.llm4s.toolapi.builtin

import org.llm4s.toolapi.builtin.http.HTTPTool
import org.llm4s.toolapi.builtin.shell.ShellTool
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * The shell tool's `executionTime` and the HTTP tool's `responseTime` are measured on the monotonic clock, not the
 * wall clock (#4033): a duration is a difference, which a wall-clock step (an NTP correction, a resumed VM) would
 * distort.
 */
class ToolClocksSpec extends AnyFlatSpec with Matchers {

  // within a few seconds of System.nanoTime; the wall clock in nanoseconds is decades off it
  private def monotonic(reading: Long): Unit =
    math.abs(reading - System.nanoTime()) should be < 5_000_000_000L

  "ShellTool's execution-time clock" should "be the monotonic clock" in {
    monotonic(ShellTool.nowNanos())
  }

  "HTTPTool's response-time clock" should "be the monotonic clock" in {
    monotonic(HTTPTool.nowNanos())
  }
}
