package org.llm4s.spiffe

import io.grpc.{
  Metadata,
  Server,
  ServerBuilder,
  ServerCall,
  ServerCallHandler,
  ServerInterceptor,
  ServerInterceptors,
  Status
}
import io.grpc.stub.StreamObserver
import io.spiffe.workloadapi.grpc.{ SpiffeWorkloadAPIGrpc, Workload }
import org.llm4s.error.{ AuthenticationError, CancelledError, ConfigurationError }
import org.llm4s.llmconnect.auth.{ IdentitySource, IdentityTokenProvider, SpiffeSocket }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.*
import scala.util.Using
import scala.util.Using.Releasable

class SpiffeIdentityReaderSpec extends AnyFlatSpec with Matchers:

  private val DefaultId = "spiffe://example.org/workload"

  private def jwt(subject: String, serial: Int): String =
    def encode(value: String) =
      Base64.getUrlEncoder.withoutPadding.encodeToString(value.getBytes(StandardCharsets.UTF_8))
    val expiry = System.currentTimeMillis() / 1000 + 3600
    val header = encode("""{"alg":"RS256","typ":"JWT"}""")
    val claims = encode(s"""{"sub":"$subject","aud":["databricks"],"exp":$expiry,"jti":"$serial"}""")
    s"$header.$claims.${encode("unverified")}"

  private enum Behaviour:
    case Answer, Silent
    case FailFirst(times: Int)

  /** A real agent refuses a call without this header, so the fake does too. */
  private val requireHeader = new ServerInterceptor:
    private val key = Metadata.Key.of("workload.spiffe.io", Metadata.ASCII_STRING_MARSHALLER)

    override def interceptCall[Req, Resp](
      call: ServerCall[Req, Resp],
      headers: Metadata,
      next: ServerCallHandler[Req, Resp]
    ): ServerCall.Listener[Req] =
      if headers.get(key) == "true" then next.startCall(call, headers)
      else
        call.close(Status.INVALID_ARGUMENT, new Metadata)
        new ServerCall.Listener[Req] {}

  /** A Workload API agent on a loopback TCP port, so the tests also run where Unix sockets do not. */
  private def withAgent[A](behaviour: Behaviour)(test: String => A): A =
    val calls = new AtomicInteger
    val service = new SpiffeWorkloadAPIGrpc.SpiffeWorkloadAPIImplBase:
      override def fetchJWTSVID(
        request: Workload.JWTSVIDRequest,
        observer: StreamObserver[Workload.JWTSVIDResponse]
      ): Unit =
        val call = calls.incrementAndGet()
        behaviour match
          case Behaviour.Silent => ()
          case Behaviour.FailFirst(times) if call <= times =>
            observer.onError(Status.UNAVAILABLE.asRuntimeException())
          case _ =>
            val id   = if request.getSpiffeId.isEmpty then DefaultId else request.getSpiffeId
            val svid = Workload.JWTSVID.newBuilder().setSpiffeId(id).setSvid(jwt(id, call))
            observer.onNext(Workload.JWTSVIDResponse.newBuilder().addSvids(svid).build())
            observer.onCompleted()
    val server: Server =
      ServerBuilder.forPort(0).addService(ServerInterceptors.intercept(service, requireHeader)).build().start()
    given Releasable[Server] = running =>
      val _ = running.shutdownNow()
    Using.resource(server)(running => test(s"tcp://127.0.0.1:${running.getPort}"))

  private def claims(token: String): String =
    new String(Base64.getUrlDecoder.decode(token.split('.')(1)), StandardCharsets.UTF_8)

  private def provider(socket: String, spiffeId: Option[String] = None): IdentityTokenProvider =
    IdentityTokenProvider.from(IdentitySource.Socket(SpiffeSocket("databricks", Some(socket), spiffeId)))

  "A SPIFFE socket source" should "read a new SVID on every fetch" in withAgent(Behaviour.Answer) { socket =>
    val source = provider(socket)
    val first  = source.current().map(_.reveal)
    val second = source.current().map(_.reveal)
    first.map(claims).getOrElse("") should include(DefaultId)
    second should not be first
  }

  it should "ask for the configured SPIFFE ID" in withAgent(Behaviour.Answer) { socket =>
    val token = provider(socket, Some("spiffe://example.org/other")).current()
    token.map(secret => claims(secret.reveal)).getOrElse("") should include("spiffe://example.org/other")
  }

  it should "give up on a silent agent" in withAgent(Behaviour.Silent) { socket =>
    val result = SpiffeWorkloadApi.fetch(Some(socket), "databricks", None, 1.second)
    result.left.map(_.message).left.getOrElse("") should include("no answer within")
  }

  it should "give a typed error naming the socket when there is no agent" in {
    val result = SpiffeWorkloadApi.fetch(Some("tcp://127.0.0.1:1"), "databricks", None, 5.seconds)
    result.left.toOption.collect { case error: AuthenticationError => error.message }.getOrElse("") should include(
      "tcp://127.0.0.1:1"
    )
  }

  "The startup check" should "retry until the agent answers" in withAgent(Behaviour.FailFirst(2)) { socket =>
    SpiffeWorkloadApi.await(Some(socket), "databricks", 30.seconds, retryDelay = 50.millis) shouldBe Right(())
  }

  it should "fail at once on a configuration error" in {
    val result = SpiffeWorkloadApi.await(Some("http://127.0.0.1:1"), "databricks", 30.seconds)
    result.left.toOption.exists(_.isInstanceOf[ConfigurationError]) shouldBe true
  }

  it should "end the wait with a CancelledError when interrupted" in withAgent(Behaviour.Silent) { socket =>
    Thread.currentThread().interrupt()
    val result  = SpiffeWorkloadApi.await(Some(socket), "databricks", 30.seconds)
    val flagSet = Thread.interrupted()
    result.left.toOption.exists(_.isInstanceOf[CancelledError]) shouldBe true
    flagSet shouldBe true
  }
