package org.llm4s.mcp

import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.{ Level, Logger }
import ch.qos.logback.core.AppenderBase
import org.llm4s.error.{ CancelledError, SimpleError }
import org.llm4s.toolapi.ToolFunction
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.slf4j.LoggerFactory

import java.util.concurrent.{ ConcurrentHashMap, CopyOnWriteArrayList, CountDownLatch, Semaphore, TimeUnit }
import java.util.concurrent.atomic.{ AtomicBoolean, AtomicInteger }
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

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

  // Checked on the lock itself: an unfair one lets a later lookup in first only if it asks as the lock is let go, which
  // a test cannot bring about reliably
  it should "rely on a fair refresh lock, so that it comes before the lookups that ask for it later" in {
    val f = new Fixture
    f.registry.withServerLock(server)(()) shouldBe Some(())
    f.registry.refreshLocks.get(server.name).isFair shouldBe true
    f.registry.close()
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

  /**
   * A registry with one connected client, whose `close` lasts until `release` has a permit; an interrupt ends it too,
   * unless it is `deaf` to that.
   */
  final private class SlowClose(deaf: Boolean = true) {
    val closing = new CountDownLatch(1)
    val closed  = new CountDownLatch(1)
    val release = new Semaphore(0)
    val kept    = new AtomicBoolean(false)
    val hurried = new AtomicBoolean(false) // whether the close was interrupted

    private val messages = new CopyOnWriteArrayList[String]()

    /** What the registry has logged at INFO and above. */
    def logged: Seq[String] = messages.asScala.toSeq

    private val registry = new MCPToolRegistry(Seq(server), initializeOnStartup = false) {
      private val log = LoggerFactory.getLogger(getClass).asInstanceOf[Logger]
      log.setLevel(Level.INFO)
      log.addAppender {
        val appender = new AppenderBase[ILoggingEvent] {
          override def append(event: ILoggingEvent): Unit = messages.add(event.getFormattedMessage): Unit
        }
        appender.start()
        appender
      }
      override private[mcp] def createMCPClient(s: MCPServerConfig): MCPClient = new MCPClient {
        override def initialize(): Result[Unit]               = Right(())
        override def getTools(): Result[Seq[ToolFunction[?]]] = Right(Seq.empty)
        override def close(): Unit = {
          closing.countDown()
          if (deaf) {
            release.acquireUninterruptibly()
            hurried.set(Thread.currentThread().isInterrupted)
          } else hurried.set(CancelledError.catchInterrupt(release.acquire()).isLeft)
          closed.countDown()
        }
      }
    }
    registry.refreshCache()

    /** A thread that is interrupted already as it closes the registry, once its client's close has begun. */
    def interruptedClose(): Thread = {
      val closer = new Thread(() => {
        Thread.currentThread().interrupt()
        registry.closeMCPClients()
        kept.set(Thread.currentThread().isInterrupted)
      })
      closer.setDaemon(true)
      closer.start()
      closing.await(5, TimeUnit.SECONDS) shouldBe true
      closer
    }
  }

  it should "wait for its clients to close on an interrupted thread, however often that is interrupted" in {
    val f      = new SlowClose()
    val closer = f.interruptedClose()
    closer.join(200)
    closer.interrupt()
    closer.join(200)
    closer.isAlive shouldBe true

    f.release.release()
    closer.join(5000)
    closer.isAlive shouldBe false
    f.kept.get shouldBe true
  }

  it should "wait a few seconds at most on an interrupted thread, and say what it gave up on" in {
    val f      = new SlowClose()
    val closer = f.interruptedClose()
    closer.join(2000)
    val waiting = closer.isAlive
    closer.join(6000)
    val returned = !closer.isAlive
    f.release.release()
    waiting shouldBe true
    returned shouldBe true
    f.kept.get shouldBe true
    // it has not been left to hang: the client's close was interrupted, which ends a server's process at once
    f.closed.await(5, TimeUnit.SECONDS) shouldBe true
    f.hurried.get shouldBe true
    val said = f.logged
    said.exists(_.contains("All MCP clients closed")) shouldBe false
    said.count(_.contains("a session may stay open")) shouldBe 1
  }

  // as one that is still fetching the API key it needs to end its session
  it should "not say that all are closed when a client was closed only by being interrupted" in {
    val f      = new SlowClose(deaf = false)
    val closer = f.interruptedClose()
    closer.join(8000)
    closer.isAlive shouldBe false
    f.closed.await(5, TimeUnit.SECONDS) shouldBe true
    f.hurried.get shouldBe true
    f.logged.exists(_.contains("All MCP clients closed")) shouldBe false
    f.logged.count(_.contains("a session may stay open")) shouldBe 1
  }

  it should "leave alone a client that a lookup made after its server was closed" in {
    val slow    = MCPServerConfig.streamableHTTP("slow", "http://127.0.0.1:1/mcp", 5.seconds)
    val entered = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    val clients = new ConcurrentHashMap[String, CopyOnWriteArrayList[StubClient]]()
    val registry = new MCPToolRegistry(Seq(server, slow), initializeOnStartup = false) {
      override private[mcp] def createMCPClient(s: MCPServerConfig): MCPClient = {
        val client = new StubClient(gated = s.name == "slow", entered, release)
        clients.computeIfAbsent(s.name, _ => new CopyOnWriteArrayList()).add(client)
        client
      }
    }
    def daemon(body: => Unit): Thread = {
      val thread = new Thread(() => body)
      thread.setDaemon(true)
      thread.start()
      thread
    }
    def stubs   = clients.get("stub")
    val refresh = daemon(registry.refreshCache()) // still at the slow server, whose lock it holds
    entered.await(5, TimeUnit.SECONDS) shouldBe true
    val deadline                      = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    def until(done: => Boolean): Unit = while (!done && System.nanoTime() < deadline) Thread.sleep(5)
    until(stubs != null && stubs.size == 1)

    val closer = daemon(registry.closeMCPClients())
    until(stubs.get(0).closed.get == 1)
    registry.withServerLock(server)(registry.createAndInitializeClient(server).isValid) shouldBe Some(true)
    stubs.size shouldBe 2
    closer.interrupt()
    until(clients.get("slow").get(0).closed.get > 0)
    release.countDown()
    closer.join(5000)
    refresh.join(5000)
    stubs.get(1).closed.get shouldBe 0
    registry.closeMCPClients()
    stubs.get(1).closed.get shouldBe 1
  }

  it should "leave no client that a refresh was about to create when its wait is interrupted" in {
    val holding = new CountDownLatch(1)
    val proceed = new Semaphore(0)
    val clients = new CopyOnWriteArrayList[StubClient]()
    val registry = new MCPToolRegistry(Seq(server), initializeOnStartup = false) {
      // read under the server's lock, before the client is created
      override private[mcp] def nowMillis(): Long = {
        if (holding.getCount > 0) { holding.countDown(); proceed.acquireUninterruptibly() }
        super.nowMillis()
      }
      override private[mcp] def createMCPClient(s: MCPServerConfig): MCPClient = {
        val client = new StubClient(gated = false, holding, holding)
        clients.add(client)
        client
      }
    }
    val refresh = new Thread(() => registry.refreshCache())
    refresh.setDaemon(true)
    refresh.start()
    holding.await(5, TimeUnit.SECONDS) shouldBe true
    val closer = new Thread(() => { Thread.currentThread().interrupt(); registry.closeMCPClients() })
    closer.setDaemon(true)
    closer.start()
    closer.join(200)
    proceed.release()
    refresh.join(5000)
    closer.join(5000)

    clients.size shouldBe 1
    clients.get(0).closed.get should be >= 1
  }

  // only a close waits for its servers once it is interrupted
  "refreshCache" should "return at once when it is interrupted" in {
    val stuck = new Semaphore(0)
    val asked = new CountDownLatch(1)
    val registry = new MCPToolRegistry(Seq(server), initializeOnStartup = false) {
      override private[mcp] def createMCPClient(s: MCPServerConfig): MCPClient = new MCPClient {
        override def initialize(): Result[Unit] = Right(())
        override def getTools(): Result[Seq[ToolFunction[?]]] = {
          asked.countDown(); stuck.acquireUninterruptibly(); Right(Seq.empty)
        }
        override def close(): Unit = ()
      }
    }
    val refresh = new Thread(() => registry.refreshCache())
    refresh.setDaemon(true)
    refresh.start()
    asked.await(5, TimeUnit.SECONDS) shouldBe true
    refresh.interrupt()
    refresh.join(2000)
    val returned = !refresh.isAlive
    stuck.release()
    returned shouldBe true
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
