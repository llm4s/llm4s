package org.llm4s.mcp

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * The server's session expiry and the registry's tool cache and backoff read the monotonic clock, not the wall clock
 * (#4033): their ages are differences, which a wall-clock step (an NTP correction, a resumed VM) would distort.
 */
class MonotonicClockSpec extends AnyFlatSpec with Matchers {

  // within a few seconds of System.nanoTime in milliseconds; the wall clock reads decades of milliseconds off it
  private def monotonic(reading: Long): Unit =
    math.abs(reading - System.nanoTime() / 1_000_000L) should be < 5_000L

  "MCPServer's session clock" should "be the monotonic clock" in {
    val server = new MCPServer(MCPServerOptions(0, "/mcp", "ClockServer", "1.0.0"), Seq.empty)
    monotonic(server.nowMillis())
  }

  "MCPToolRegistry's cache and backoff clock" should "be the monotonic clock" in {
    val registry = new MCPToolRegistry(Seq.empty, initializeOnStartup = false)
    try monotonic(registry.nowMillis())
    finally registry.close()
  }
}
