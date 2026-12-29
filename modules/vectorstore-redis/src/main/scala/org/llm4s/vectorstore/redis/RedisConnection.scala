package org.llm4s.vectorstore.redis

import org.llm4s.types.ProviderModelTypes.ProviderId
import org.llm4s.util.{ DurationRounding, Redaction }
import org.llm4s.error.{
  AuthenticationError,
  ConfigurationError,
  LLMError,
  NetworkError,
  ProcessingError,
  TimeoutError
}
import org.llm4s.types.Result
import org.apache.commons.pool2.PooledObject
import redis.clients.jedis.commands.ProtocolCommand
import redis.clients.jedis.exceptions.{ JedisAccessControlException, JedisConnectionException, JedisDataException }
import redis.clients.jedis.{
  CommandArguments,
  Connection,
  ConnectionFactory,
  ConnectionPool,
  ConnectionPoolConfig,
  DefaultJedisClientConfig,
  DefaultJedisSocketFactory,
  HostAndPort,
  JedisSocketFactory,
  RedisProtocol,
  SSLSocketWrapper,
  SslOptions
}

import java.net.{ Socket, SocketTimeoutException }
import java.nio.charset.StandardCharsets
import java.util.concurrent.{ ScheduledThreadPoolExecutor, TimeUnit }
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLSocket
import scala.concurrent.duration.FiniteDuration
import scala.jdk.CollectionConverters.*
import scala.util.{ Failure, Try, Using }

/** One RESP2 reply, as [[RedisVectorStore]] reads it. */
private[redis] enum RedisReply {

  /** A bulk or simple string. */
  case Bulk(bytes: Array[Byte])

  /** An integer. */
  case Integer(value: Long)

  /** An array, possibly nested. */
  case Arr(items: Seq[RedisReply])

  /** The null reply. */
  case Nil

  /** An error reply: the server refused the command. */
  case Error(message: String)

  /** The reply as text: a bulk string decoded as UTF-8, an integer's digits, otherwise `None`. */
  def text: Option[String] = this match {
    case Bulk(bytes) => Some(new String(bytes, StandardCharsets.UTF_8))
    case Integer(v)  => Some(v.toString)
    case _           => None
  }
}

private[redis] object RedisReply {

  /** A bulk string holding `s` in UTF-8. */
  def str(s: String): RedisReply = Bulk(s.getBytes(StandardCharsets.UTF_8))

  /** The `OK` status reply. */
  val Ok: RedisReply = str("OK")
}

/**
 * The commands [[RedisVectorStore]] sends, as raw RESP arguments (the command name first). An internal seam: the
 * store's unit tests replace it with a fake that records every command, and the client library stays out of the
 * public API.
 *
 * A transport failure is a `Left`; a reply, including an error reply, is a `Right`, for the store to interpret.
 */
private[redis] trait RedisConnection {

  /** Sends one command. */
  def execute(command: Seq[Array[Byte]]): Result[RedisReply]

  /** Sends `commands` in one round trip; the replies come back in order, one per command. */
  def pipeline(commands: Seq[Seq[Array[Byte]]]): Result[Seq[RedisReply]]

  /** Releases the connections. */
  def close(): Unit
}

/** A [[RedisConnection]] over a pool of Jedis connections. Each command or pipeline has `timeout`, sending included. */
final private[redis] class JedisConnection(pool: ConnectionPool, endpoint: String, timeout: FiniteDuration)
    extends RedisConnection {

  import JedisConnection.*

  // Ends the exchanges whose time is up. Its thread starts with the first exchange
  private val deadlines = {
    val executor = new ScheduledThreadPoolExecutor(
      1,
      (task: Runnable) => {
        val thread = new Thread(task, "llm4s-redis-timeout")
        thread.setDaemon(true)
        thread
      }
    )
    executor.setRemoveOnCancelPolicy(true)
    executor
  }

  override def execute(command: Seq[Array[Byte]]): Result[RedisReply] =
    exchange(_.executeCommand(arguments(command))) match {
      case Right(reply) => Right(fromJedis(reply))
      case Left(e)      => toReplyOrError(e, endpoint, timeout)
    }

  override def pipeline(commands: Seq[Seq[Array[Byte]]]): Result[Seq[RedisReply]] =
    if (commands.isEmpty) Right(Seq.empty)
    else
      exchange { connection =>
        commands.foreach(c => connection.sendCommand(arguments(c)))
        connection.getMany(commands.size).asScala.toSeq.map(fromJedis)
      }.left.map(e => failure(e, endpoint, timeout))

  /**
   * Runs `run` on a pooled connection, and closes that connection when `timeout` is up, which ends a send or a read
   * that is blocked. The socket's own timeout covers one read, and no send: without this, a call to a server that stops
   * reading blocks until the operating system gives up on the connection (#4425).
   */
  private def exchange[A](run: Connection => A): Either[Throwable, A] =
    Try(Using.resource(pool.getResource) { connection =>
      // set by whichever is first, the exchange or its deadline, so a connection back in the pool is never closed
      val ended = new AtomicBoolean(false)
      val deadline = deadlines.schedule(
        (() => if (ended.compareAndSet(false, true)) connection.forceDisconnect()): Runnable,
        DurationRounding.ceilMillis(timeout),
        TimeUnit.MILLISECONDS
      )
      val result = Try(run(connection))
      deadline.cancel(false): Unit
      if (ended.compareAndSet(false, true)) result.get
      else {
        connection.setBroken() // the deadline may only now be closing it
        result.recoverWith { case e: JedisConnectionException =>
          Failure(new JedisConnectionException(new SocketTimeoutException(e.getMessage)))
        }.get
      }
    }).toEither

  /** Closes the pool. An exchange that is still running keeps its deadline. */
  override def close(): Unit = {
    pool.close()
    deadlines.shutdown()
  }
}

private[redis] object JedisConnection {

  /** The Jedis client settings for `config`: timeouts, TLS, database, and the user and password it holds. */
  private[redis] def clientConfig(
    config: RedisConfig,
    tls: SslOptions = SslOptions.defaults()
  ): redis.clients.jedis.JedisClientConfig = {
    // rounded up: Jedis and the socket read 0 as no timeout, so a timeout under 1 ms must not become 0 (#3935)
    val millis = DurationRounding.ceilMillisInt(config.timeout)
    val base = DefaultJedisClientConfig
      .builder()
      .protocol(RedisProtocol.RESP2)
      .database(config.database)
      .connectionTimeoutMillis(millis)
      .socketTimeoutMillis(millis)
      .clientName("llm4s-vectorstore")
    val secured  = if (config.tls) base.sslOptions(tls) else base
    val withUser = config.username.fold(secured)(secured.user)
    config.password.fold(withUser)(p => withUser.password(p.reveal)).build()
  }

  /** A pool of connections to `config`'s server, speaking RESP2. None is opened until the first command. */
  def apply(config: RedisConfig, tls: SslOptions = SslOptions.defaults()): Result[JedisConnection] =
    Try {
      val opener   = sockets(config, tls)
      val settings = clientConfig(config, tls)
      // a socket factory of its own for every connection, so that each opens one socket
      val connections = new ConnectionFactory(opener, settings) {
        override def makeObject(): PooledObject[Connection] = new ConnectionFactory(once(opener), settings).makeObject()
      }
      new ConnectionPool(connections, new ConnectionPoolConfig())
    }.toEither.left
      .map(e =>
        ConfigurationError(
          s"Cannot create a Redis client for ${config.host}:${config.port}: ${Redaction.scrubKnown(e.getMessage)}"
        )
      )
      .map(pool => new JedisConnection(pool, s"${config.host}:${config.port}", config.timeout))

  /** Opens the sockets as Jedis does by itself, but a TLS one as a [[TlsSocket]]. */
  private def sockets(config: RedisConfig, tls: SslOptions): JedisSocketFactory = {
    val server = new HostAndPort(config.host, config.port)
    val tcp    = new DefaultJedisSocketFactory(server, clientConfig(config.withTls(false)))
    if (config.tls) () => overTls(tcp.createSocket(), server, tls) else tcp
  }

  /**
   * Opens one socket and no other. A Jedis connection whose socket was closed opens a new one for its next command, so a
   * pipeline whose time is up between two commands would send the rest there: without a deadline, and before `AUTH` and
   * `SELECT`, so to database 0.
   */
  private def once(sockets: JedisSocketFactory): JedisSocketFactory = {
    val opened = new AtomicBoolean(false)
    () =>
      if (opened.compareAndSet(false, true)) sockets.createSocket()
      else throw new JedisConnectionException("The connection is closed")
  }

  private def overTls(plain: Socket, server: HostAndPort, tls: SslOptions): Socket =
    Try {
      // creating the context also sets, in the parameters, that the certificate must name this server
      val context = tls.createSslContext()
      val secured = context.getSocketFactory.createSocket(plain, server.getHost, server.getPort, true)
      val socket  = new TlsSocket(secured.asInstanceOf[SSLSocket], plain)
      socket.setSSLParameters(tls.getSslParameters)
      socket
    }.recoverWith { case e =>
      plain.close()
      Failure(new JedisConnectionException("Failed to create socket.", e))
    }.get

  /**
   * A TLS socket that closes the socket under it first. Closing only the TLS one would wait for the server's answer, up
   * to the read timeout, and keep a blocked send, and every later deadline, waiting too.
   */
  final private class TlsSocket(secured: SSLSocket, plain: Socket) extends SSLSocketWrapper(secured, plain) {
    override def close(): Unit = {
      Try(plain.close()): Unit
      super.close()
    }
  }

  /** A raw command: its name, then its arguments. */
  private def arguments(command: Seq[Array[Byte]]): CommandArguments = {
    val name = command.head
    command.tail.foldLeft(new CommandArguments(new ProtocolCommand { override def getRaw: Array[Byte] = name }))(
      (args, arg) => args.add(arg)
    )
  }

  /** A Jedis reply object as a [[RedisReply]]; an exception inside a pipeline's or a transaction's replies is an error. */
  def fromJedis(reply: Any): RedisReply = reply match {
    case null                    => RedisReply.Nil
    case bytes: Array[Byte]      => RedisReply.Bulk(bytes)
    case n: java.lang.Long       => RedisReply.Integer(n.longValue)
    case list: java.util.List[?] => RedisReply.Arr(list.asScala.toSeq.map(fromJedis))
    case e: JedisDataException =>
      RedisReply.Error(Option(Redaction.scrubKnown(e.getMessage)).getOrElse(e.getClass.getSimpleName))
    case other => RedisReply.str(other.toString)
  }

  /**
   * An exception thrown by a command: an error reply for a server's refusal (so the store can tell "no such index"
   * from a failure), an [[org.llm4s.error.LLMError]] otherwise.
   */
  def toReplyOrError(e: Throwable, endpoint: String, timeout: FiniteDuration): Result[RedisReply] = e match {
    case _: JedisAccessControlException => Left(failure(e, endpoint, timeout))
    case refused: JedisDataException =>
      Right(RedisReply.Error(Option(Redaction.scrubKnown(refused.getMessage)).getOrElse("error")))
    case other => Left(failure(other, endpoint, timeout))
  }

  /** The [[org.llm4s.error.LLMError]] for an exception a command or a pipeline threw. */
  def failure(e: Throwable, endpoint: String, timeout: FiniteDuration): LLMError = e match {
    case denied: JedisAccessControlException =>
      AuthenticationError(
        ProviderId("redis"),
        s"Redis refused the credentials: ${Redaction.scrubKnown(denied.getMessage)}"
      )
    case c: JedisConnectionException if Option(c.getCause).exists(_.isInstanceOf[SocketTimeoutException]) =>
      TimeoutError(s"Redis at $endpoint did not answer within $timeout", timeout, "redis")
    case c: JedisConnectionException =>
      NetworkError(s"Cannot reach Redis at $endpoint: ${Redaction.scrubKnown(c.getMessage)}", Some(c), endpoint)
    case other =>
      ProcessingError(
        "redis-store",
        s"Redis command failed: ${other.getClass.getSimpleName}: ${Redaction.scrubKnown(other.getMessage)}"
      )
  }
}
