package org.llm4s.vectorstore.redis

import org.llm4s.error.{ AuthenticationError, NetworkError, ProcessingError, TimeoutError }
import org.llm4s.security.{ KnownSecrets, Secret }
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import redis.clients.jedis.exceptions.{ JedisAccessControlException, JedisConnectionException, JedisDataException }

import java.net.{ ServerSocket, SocketTimeoutException }
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Using

class JedisConnectionSpec extends AnyFlatSpec with Matchers with EitherValues {

  import JedisConnection.*

  "fromJedis" should "read every Jedis reply shape" in {
    fromJedis(null) shouldBe RedisReply.Nil
    fromJedis("OK".getBytes).text shouldBe Some("OK")
    fromJedis(java.lang.Long.valueOf(4L)) shouldBe RedisReply.Integer(4L)
    fromJedis(List[Any]("a".getBytes, java.lang.Long.valueOf(1L)).asJava) match {
      case RedisReply.Arr(Seq(a, b)) =>
        a.text shouldBe Some("a")
        b shouldBe RedisReply.Integer(1L)
      case other => fail(s"not an array: $other")
    }
    fromJedis(new JedisDataException("ERR nope")) shouldBe RedisReply.Error("ERR nope")
    fromJedis(new JedisDataException(null: String)) shouldBe RedisReply.Error("JedisDataException")
    fromJedis(java.lang.Double.valueOf(1.5)).text shouldBe Some("1.5")
  }

  "toReplyOrError" should "keep a server's refusal as an error reply and map the rest to errors" in {
    val timeout = 1.second
    toReplyOrError(new JedisDataException("Unknown index name"), "h:1", timeout) shouldBe
      Right(RedisReply.Error("Unknown index name"))
    toReplyOrError(new JedisDataException(null: String), "h:1", timeout) shouldBe Right(RedisReply.Error("error"))
    toReplyOrError(new JedisAccessControlException("WRONGPASS"), "h:1", timeout).left.value shouldBe
      an[AuthenticationError]
    toReplyOrError(new JedisConnectionException("refused"), "h:1", timeout).left.value shouldBe a[NetworkError]
    val slow =
      toReplyOrError(new JedisConnectionException(new SocketTimeoutException("Read timed out")), "h:1", timeout)
    slow.left.value shouldBe a[TimeoutError]
    toReplyOrError(new IllegalStateException("odd"), "h:1", timeout).left.value shouldBe a[ProcessingError]
  }

  "JedisConnection" should "report a server it cannot reach, for a command and for a pipeline" in {
    val port       = Using.resource(new ServerSocket(0))(_.getLocalPort) // free, and closed again: nothing listens
    val connection = JedisConnection(RedisConfig(host = "127.0.0.1", port = port, timeout = 2.seconds)).value
    connection.execute(Seq("PING".getBytes)).left.value shouldBe a[NetworkError]
    connection.pipeline(Seq(Seq("PING".getBytes))).left.value shouldBe a[NetworkError]
    connection.pipeline(Seq.empty) shouldBe Right(Seq.empty)
    connection.close()
  }

  it should "read an error inside the reply to an EXEC, which does not fail the pipeline (#4437)" in
    Using.resource(new StalledRedis(tls = false)) { server =>
      val connection = JedisConnection(RedisConfig(host = "127.0.0.1", port = server.port)).value
      try
        connection.pipeline(Seq("MULTI", "EXEC").map(name => Seq(name.getBytes))).value.last shouldBe
          RedisReply.Arr(Seq(RedisReply.Integer(1L), RedisReply.Error("ERR refused inside")))
      finally connection.close()
    }

  it should "build a client with credentials and TLS" in {
    val config     = RedisConfig(username = Some("app"), password = Some(Secret("pw")), tls = true, database = 1)
    val connection = JedisConnection(config).value
    connection.close()
    JedisConnection(RedisConfig(password = Some(Secret("pw")))).value.close()
  }

  it should "send the real password, not the masked one, to the client" in {
    val client = JedisConnection.clientConfig(RedisConfig(username = Some("app"), password = Some(Secret("pw-real-1"))))
    (client.getUser, client.getPassword) shouldBe ("app", "pw-real-1")
  }

  it should "round a timeout up to whole milliseconds, since Jedis reads 0 as no timeout (#3935)" in {
    def timeouts(t: FiniteDuration) = {
      val client = JedisConnection.clientConfig(RedisConfig(timeout = t))
      (client.getConnectionTimeoutMillis, client.getSocketTimeoutMillis)
    }
    timeouts(500.micros) shouldBe ((1, 1))
    timeouts(1500.micros) shouldBe ((2, 2))
    timeouts(1.nanosecond) shouldBe ((1, 1))
    timeouts(2.seconds) shouldBe ((2000, 2000))
  }

  it should "keep a registered credential out of the errors it builds from exceptions (#1932)" in KnownSecrets
    .isolated {
      Secret("redis-password-0001")
      val failures = Seq(
        new JedisAccessControlException("WRONGPASS redis-password-0001"),
        new JedisConnectionException("cannot connect with redis-password-0001"),
        new IllegalStateException("unexpected redis-password-0001")
      ).map(e => JedisConnection.failure(e, "localhost:6379", 1.second))
      failures.foreach(f => (f.message should not).include("redis-password-0001"))
      JedisConnection.fromJedis(new JedisDataException("ERR redis-password-0001")) match {
        case RedisReply.Error(text) => (text should not).include("redis-password-0001")
        case other                  => fail(s"expected an error reply, got $other")
      }
    }
}
