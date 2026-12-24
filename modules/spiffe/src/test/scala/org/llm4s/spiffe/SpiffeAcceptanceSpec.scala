package org.llm4s.spiffe

import io.grpc.{ Server, ServerBuilder }
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import io.grpc.netty.shaded.io.netty.channel.epoll.{ Epoll, EpollIoHandler, EpollServerDomainSocketChannel }
import io.grpc.netty.shaded.io.netty.channel.unix.DomainSocketAddress
import io.grpc.stub.StreamObserver
import io.spiffe.workloadapi.grpc.{ SpiffeWorkloadAPIGrpc, Workload }
import org.llm4s.llmconnect.model.{ CompletionOptions, Conversation, UserMessage }
import org.llm4s.llmconnect.provider.OpenAICompatibleProvider
import org.llm4s.llmconnect.spi.ProviderRegistry
import org.llm4s.testkit.{ FakeTokenExchangeServer, ProviderModuleChecks, ProviderTestConfig }
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import scala.util.Using
import scala.util.Using.Releasable

/** The acceptance criteria of #4294: a chat call with only the socket, rotation, and a real Unix socket. */
class SpiffeAcceptanceSpec extends AnyFlatSpec with Matchers with EitherValues with ProviderModuleChecks:

  private given ProviderRegistry = ProviderRegistry.default

  private given Releasable[Server] = server =>
    val _ = server.shutdownNow()

  private def jwt(serial: Int): String =
    def encode(value: String) =
      Base64.getUrlEncoder.withoutPadding.encodeToString(value.getBytes(StandardCharsets.UTF_8))
    val expiry = System.currentTimeMillis() / 1000 + 3600
    val header = encode("""{"alg":"RS256","typ":"JWT"}""")
    val claims =
      encode(s"""{"sub":"spiffe://example.org/workload","aud":["databricks"],"exp":$expiry,"jti":"$serial"}""")
    s"$header.$claims.${encode("unverified")}"

  /** Issues a different SVID on every call, as a rotating agent would. */
  private def agent(): SpiffeWorkloadAPIGrpc.SpiffeWorkloadAPIImplBase =
    val calls = new AtomicInteger
    new SpiffeWorkloadAPIGrpc.SpiffeWorkloadAPIImplBase:
      override def fetchJWTSVID(
        request: Workload.JWTSVIDRequest,
        observer: StreamObserver[Workload.JWTSVIDResponse]
      ): Unit =
        val svid = Workload.JWTSVID
          .newBuilder()
          .setSpiffeId("spiffe://example.org/workload")
          .setSvid(jwt(calls.incrementAndGet()))
        observer.onNext(Workload.JWTSVIDResponse.newBuilder().addSvids(svid).build())
        observer.onCompleted()

  "A chat call configured with only the socket" should "authenticate, and pick up a rotated SVID" in
    Using.resource(ServerBuilder.forPort(0).addService(agent()).build().start()) { server =>
      FakeTokenExchangeServer.withServer { fake =>
        val section = ProviderTestConfig
          .loadSection(
            "main",
            s"""llm4s.providers.main {
               |  provider = "openai-compatible"
               |  model    = "databricks-model"
               |  baseUrl  = "${fake.baseUrl}/serving-endpoints"
               |  auth {
               |    identityTokenSocket   = "tcp://127.0.0.1:${server.getPort}"
               |    identityTokenAudience = "databricks"
               |    tokenUrl = "${fake.baseUrl}${FakeTokenExchangeServer.TokenPath}"
               |  }
               |}""".stripMargin
          )
          .value
        val client       = assertBuildsClient(OpenAICompatibleProvider, section)
        val conversation = Conversation(Seq(UserMessage("hi")))

        client.complete(conversation, CompletionOptions()).isRight shouldBe true
        // A 401 makes the client exchange again, with the same client instance.
        fake.rejectNextApiCalls(1)
        client.complete(conversation, CompletionOptions()).isRight shouldBe true

        val subjects = fake.exchanges.map(_("subject_token"))
        subjects.size shouldBe 2
        subjects.distinct.size shouldBe 2
      }
    }

  "A SPIFFE socket source" should "fetch over a Unix socket" in {
    assume(Epoll.isAvailable, "needs Linux")
    val directory = Files.createTempDirectory("spiffe")
    val socket    = directory.resolve("agent.sock")
    val group = new io.grpc.netty.shaded.io.netty.channel.MultiThreadIoEventLoopGroup(1, EpollIoHandler.newFactory())
    val builder = NettyServerBuilder
      .forAddress(new DomainSocketAddress(socket.toString))
      .channelType(classOf[EpollServerDomainSocketChannel])
      .bossEventLoopGroup(group)
      .workerEventLoopGroup(group)
      .addService(agent())

    Using.resource(builder.build().start()) { _ =>
      SpiffeWorkloadApi
        .fetch(Some(s"unix://$socket"), "databricks", None, SpiffeWorkloadApi.DefaultTimeout)
        .isRight shouldBe true
    }

    val _ = group.shutdownGracefully()
    val _ = Files.deleteIfExists(socket)
    val _ = Files.deleteIfExists(directory)
  }
