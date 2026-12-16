package org.llm4s.mcp

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.*

/** A server's refresh lock is released whatever the work under it throws (#3992). */
class MCPToolRegistryLockReleaseSpec extends AnyFlatSpec with Matchers {

  private val server = MCPServerConfig.streamableHTTP("stub", "http://127.0.0.1:1/mcp", 5.seconds)

  private def registry = new MCPToolRegistry(Seq(server), initializeOnStartup = false)

  /** What a different thread gets from the lock: it can take it, or it is still waiting after two seconds. */
  private def lockTakenElsewhere(registry: MCPToolRegistry): Option[Int] = {
    val result = new AtomicReference[Option[Int]](None)
    val worker = new Thread(() => result.set(registry.withServerLock(server)(1)))
    worker.setDaemon(true)
    worker.start()
    worker.join(2000)
    if (worker.isAlive) worker.interrupt()
    result.get()
  }

  "withServerLock" should "release the lock when the body throws a fatal error" in {
    val r = registry
    // `Try` does not catch a LinkageError, as it does not catch a StackOverflowError or an OutOfMemoryError
    val thrown =
      try { r.withServerLock[Int](server)(throw new LinkageError("fatal")); None }
      catch { case e: LinkageError => Some(e) }

    thrown should not be empty
    lockTakenElsewhere(r) shouldBe Some(1)
  }

  it should "release the lock when the body throws an exception" in {
    val r = registry
    val thrown =
      try { r.withServerLock[Int](server)(throw new IllegalStateException("boom")); None }
      catch { case e: IllegalStateException => Some(e) }

    thrown should not be empty
    lockTakenElsewhere(r) shouldBe Some(1)
  }

  it should "return the body's value and release the lock" in {
    val r = registry

    r.withServerLock(server)(41 + 1) shouldBe Some(42)
    lockTakenElsewhere(r) shouldBe Some(1)
  }
}
