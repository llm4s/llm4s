package org.llm4s.mcp

import org.llm4s.error.SimpleError
import org.llm4s.toolapi.ToolFunction
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.{ CopyOnWriteArrayList, CountDownLatch, TimeUnit }
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.*

/** `closeMCPClients()` and `healthCheck()` work under the server's refresh lock, as a refresh does (#3992). */
class MCPToolRegistryCloseLockSpec extends AnyFlatSpec with Matchers {

  private val server = MCPServerConfig.streamableHTTP("stub", "http://127.0.0.1:1/mcp", 5.seconds)

  /** The first client's `getTools` stops at `entered` and waits for `release`, then fails; later clients answer. */
  final private class StubClient(gated: Boolean, entered: CountDownLatch, release: CountDownLatch) extends MCPClient {
    val closed = new AtomicInteger(0)
    val pings  = new AtomicInteger(0)

    override def initialize(): Result[Unit] = Right(())
    override def getTools(): Result[Seq[ToolFunction[?]]] =
      if (gated) {
        entered.countDown()
        release.await(10, TimeUnit.SECONDS)
        Left(SimpleError("the server went away"))
      } else Right(Seq.empty)
    override def ping(): Result[Unit] = { val _ = pings.incrementAndGet(); Right(()) }
    override def close(): Unit        = { val _ = closed.incrementAndGet() }
  }

  final private class Fixture {
    val entered = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    val clients = new CopyOnWriteArrayList[StubClient]()

    val registry: MCPToolRegistry =
      new MCPToolRegistry(Seq(server), initializeOnStartup = false) {
        override private[mcp] def createMCPClient(s: MCPServerConfig): MCPClient = {
          val client = new StubClient(gated = clients.isEmpty, entered, release)
          clients.add(client)
          client
        }
      }

    private def daemon(body: => Unit): Thread = {
      val thread = new Thread(() => body)
      thread.setDaemon(true)
      thread.start()
      thread
    }

    /** Starts a refresh that stops inside the first client's `getTools`, holding the server's lock. */
    def refreshInFlight(): Thread = {
      val refresh = daemon(registry.refreshCache())
      entered.await(5, TimeUnit.SECONDS) shouldBe true
      refresh
    }

    def inThread(body: => Unit): Thread = daemon(body)

    def finish(threads: Thread*): Unit = {
      release.countDown()
      threads.foreach(_.join(5000))
      registry.close()
    }
  }

  "closeMCPClients" should "wait for a refresh in flight, and leave no backoff behind (#3992)" in {
    val f       = new Fixture
    val refresh = f.refreshInFlight()
    val closer  = f.inThread(f.registry.closeMCPClients())

    closer.join(300)
    closer.isAlive shouldBe true // still waiting for the refresh's lock

    f.finish(refresh, closer)
    closer.isAlive shouldBe false

    // the failed refresh did not leave the server in backoff: the next lookup dials it again
    f.registry.tools
    f.clients.size shouldBe 2
  }

  it should "close the client all the same when its wait is interrupted" in {
    val f       = new Fixture
    val refresh = f.refreshInFlight()
    val closer  = f.inThread(f.registry.closeMCPClients())

    closer.join(200)
    closer.interrupt()

    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    while (f.clients.get(0).closed.get == 0 && System.nanoTime() < deadline) Thread.sleep(20)

    f.clients.get(0).closed.get should be >= 1
    f.finish(refresh, closer)
  }

  "healthCheck" should "not run beside a refresh of the same server (#3992)" in {
    val f                = new Fixture
    val refresh          = f.refreshInFlight()
    @volatile var result = Map.empty[String, Boolean]
    val checker          = f.inThread { result = f.registry.healthCheck() }

    checker.join(300)
    checker.isAlive shouldBe true
    f.clients.get(0).pings.get shouldBe 0

    f.release.countDown()
    checker.join(5000)
    refresh.join(5000)

    result.keySet shouldBe Set("stub")
    f.registry.close()
  }
}
