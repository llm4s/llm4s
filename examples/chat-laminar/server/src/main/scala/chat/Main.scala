package chat

import cats.effect.{ IO, IOApp, Resource }
import com.comcast.ip4s.*
import org.http4s.ember.server.EmberServerBuilder
import org.llm4s.effect.cats.LLMClientIO
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }

/** Serves on http://localhost:8080. Offline by default; set CHAT_LIVE=1 to use the configured provider. */
object Main extends IOApp.Simple {

  private val client: Resource[IO, LLMClientIO[IO]] =
    if (sys.env.contains("CHAT_LIVE")) LLMClientIO.resource[IO]
    else Resource.pure(LLMClientIO[IO](ScriptedLLMClient.always(Reply.text("Hello from the fake model."))))

  def run: IO[Unit] =
    client
      .evalMap(_.agent("laminar-chat")(_.withStreaming()))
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
