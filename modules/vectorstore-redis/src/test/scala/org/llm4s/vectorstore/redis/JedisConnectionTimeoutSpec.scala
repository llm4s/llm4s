package org.llm4s.vectorstore.redis

import org.llm4s.error.{ NetworkError, TimeoutError }
import org.llm4s.testutil.TestTls
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import redis.clients.jedis.SslOptions

import java.util.concurrent.{ CompletableFuture, Executor, TimeUnit }
import scala.concurrent.duration.*
import scala.util.{ Try, Using }

/** `RedisConfig.timeout` ends a call in every phase, sending included (#4425). */
class JedisConnectionTimeoutSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val timeout = 1.second

  // how long a call may take at most: the timeout and a lot of room, for a busy machine
  private val inTime = 10.seconds

  // more than the socket buffers of both sides hold, so that sending it blocks
  private val large = new Array[Byte](32 * 1024 * 1024)

  private def command(name: String, args: Array[Byte]*): Seq[Array[Byte]] = name.getBytes +: args

  private def trusted: SslOptions =
    SslOptions.builder().truststore(TestTls.trustStore.toFile, TestTls.Password.toCharArray).build()

  private def withServer[A](tls: Boolean)(test: (StalledRedis, JedisConnection) => A): A =
    Using.resource(new StalledRedis(tls)) { server =>
      val config     = RedisConfig(host = "127.0.0.1", port = server.port, tls = tls, timeout = timeout)
      val connection = JedisConnection(config, trusted).value
      try test(server, connection)
      finally connection.close()
    }

  // a thread for each call: the common pool has too few on a machine with few cores
  private val threads: Executor = task => {
    val thread = new Thread(task, "redis-call")
    thread.setDaemon(true)
    thread.start()
  }

  /** The result of `call`, and how long it took; fails when it has not returned in 20 seconds. */
  private def timed[A](call: => Result[A]): (Result[A], FiniteDuration) = {
    val start  = System.nanoTime()
    val result = CompletableFuture.supplyAsync(() => call, threads).get(20, TimeUnit.SECONDS)
    (result, (System.nanoTime() - start).nanos)
  }

  private def shouldTimeOut[A](call: => Result[A]): Unit = {
    val (result, took) = timed(call)
    result.left.value shouldBe a[TimeoutError]
    took should be >= timeout
    took should be < inTime
  }

  Seq(false -> "plain TCP", true -> "TLS").foreach { case (tls, transport) =>
    s"JedisConnection over $transport" should "end a command that the server stops reading" in
      withServer(tls)((_, connection) => shouldTimeOut(connection.execute(command("STALL", large))))

    it should "end a pipeline that the server stops reading" in withServer(tls) { (_, connection) =>
      val rest = Seq.fill(32)(command("SET", "key".getBytes, new Array[Byte](1024 * 1024)))
      shouldTimeOut(connection.pipeline(command("STALL") +: rest))
    }

    it should "send no more of a pipeline when its time is up between two commands" in withServer(tls) {
      (server, connection) =>
        // a pipeline reads its commands as it sends them, so the third one comes when the time is already up
        val commands = LazyList(1, 2, 3).map {
          case 3 =>
            Thread.sleep(timeout.toMillis + 500)
            command("STALL", large)
          case _ => command("PING")
        }
        shouldTimeOut(connection.pipeline(commands))
        server.commands should contain("HELLO")
        (server.commands should not).contain("STALL")
    }

    it should "end every one of several calls in time" in withServer(tls) { (_, connection) =>
      val start = System.nanoTime()
      val calls =
        Seq.fill(6)(CompletableFuture.supplyAsync(() => connection.execute(command("STALL", large)), threads))
      calls.foreach(_.get(20, TimeUnit.SECONDS).left.value shouldBe a[TimeoutError])
      (System.nanoTime() - start).nanos should be < inTime
    }

    it should "end a command that the server does not answer" in
      withServer(tls)((_, connection) => shouldTimeOut(connection.execute(command("STALL"))))

    it should "end a command whose reply takes longer, though no single read does" in
      withServer(tls)((_, connection) => shouldTimeOut(connection.execute(command("DRIP"))))

    it should "open a new connection for the next command after one that ended" in withServer(tls) {
      (server, connection) =>
        shouldTimeOut(connection.execute(command("STALL", large)))
        timed(connection.execute(command("PING")))._1.value.text shouldBe Some("OK")
        server.connections shouldBe 2
    }

    it should "keep a connection whose commands end in time" in withServer(tls) { (server, connection) =>
      connection.execute(command("PING", new Array[Byte](1024 * 1024))).value.text shouldBe Some("OK")
      Thread.sleep(timeout.toMillis + 500) // the first command's time is up, and must not end the connection now
      connection.pipeline(Seq.fill(3)(command("PING"))).value.map(_.text) shouldBe Seq.fill(3)(Some("OK"))
      server.connections shouldBe 1
    }
  }

  "JedisConnection over TLS" should "refuse a certificate that the client does not trust" in
    Using.resource(new StalledRedis(tls = true)) { server =>
      refusal(RedisConfig(host = "127.0.0.1", port = server.port, tls = true)) should include("PKIX")
    }

  it should "refuse a trusted certificate for another host" in {
    // the certificate names 127.0.0.1 only; not every machine has the IPv6 loopback address
    val elsewhere = Try(new StalledRedis(tls = true, address = "::1"))
    assume(elsewhere.isSuccess)
    Using.resource(elsewhere.get) { server =>
      refusal(RedisConfig(host = "::1", port = server.port, tls = true), trusted) should include("::1 found")
    }
  }

  private def refusal(config: RedisConfig, tls: SslOptions = SslOptions.defaults()): String =
    Using.resource(JedisConnection(config, tls).value) { connection =>
      connection.execute(command("PING")).left.value match {
        case e: NetworkError =>
          Iterator.iterate[Throwable](e.cause.orNull)(_.getCause).takeWhile(_ != null).mkString(" ")
        case other => fail(s"expected a NetworkError, got $other")
      }
    }(_.close())

  "A closed JedisConnection" should "leave no thread behind" in {
    def deadlines =
      Thread.getAllStackTraces.keySet.toArray(Array.empty[Thread]).count(_.getName == "llm4s-redis-timeout")
    withServer(tls = false)((_, connection) => connection.execute(command("PING")).value.text shouldBe Some("OK"))
    val until = System.nanoTime() + 5.seconds.toNanos
    while (deadlines > 0 && System.nanoTime() < until) Thread.sleep(20)
    deadlines shouldBe 0
  }
}
