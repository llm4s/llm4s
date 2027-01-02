package chat

import cats.effect.{ IO, IOApp, Resource }
import com.comcast.ip4s.*
import org.http4s.ember.server.EmberServerBuilder
import org.llm4s.effect.cats.LLMClientIO

/** Serves on http://localhost:8080. Offline by default; set CHAT_LIVE=1 to use the configured provider. */
object Main extends IOApp.Simple {

  private val client: Resource[IO, LLMClientIO[IO]] =
    if (sys.env.contains("CHAT_LIVE")) LLMClientIO.resource[IO]
    else Resource.pure(LLMClientIO[IO](FakeModel()))

  def run: IO[Unit] =
    client
      .evalMap { llm =>
        IO.fromEither(Tools.registry.left.map(e => new IllegalStateException(e.message)))
          .flatMap(tools => llm.agent("laminar-chat")(_.withStreaming().withTools(tools)))
      }
      .flatMap { agent =>
        EmberServerBuilder
          .default[IO]
          .withHost(host"127.0.0.1")
          .withPort(port"8080")
          .withHttpApp(new Routes(agent).routes.orNotFound)
          .build
      }
      .useForever
}
