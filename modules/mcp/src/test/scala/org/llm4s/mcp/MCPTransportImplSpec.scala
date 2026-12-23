package org.llm4s.mcp

import org.llm4s.error.CancelledError
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.CountDownLatch

/** The transports' shared helpers. */
class MCPTransportImplSpec extends AnyFlatSpec with Matchers {

  "MCPTransportImpl.joinKeepingInterrupt" should "return on an interrupted thread, with the interrupt still set" in {
    // a thread that is certainly alive at the join: Thread.join on an ended thread never checks the interrupt
    val release = new CountDownLatch(1)
    val thread  = new Thread(() => CancelledError.catchInterrupt(release.await()): Unit)
    thread.setDaemon(true)
    thread.start()

    Thread.currentThread().interrupt()
    val outcome     = CancelledError.catchInterrupt(MCPTransportImpl.joinKeepingInterrupt(thread, 1000))
    val interrupted = Thread.interrupted()
    release.countDown()

    outcome shouldBe Right(())
    interrupted shouldBe true
  }
}
