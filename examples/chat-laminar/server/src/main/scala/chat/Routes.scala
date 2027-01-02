package chat

import cats.effect.IO
import fs2.Stream
import org.http4s.{ HttpRoutes, ServerSentEvent, StaticFile }
import org.http4s.dsl.io.*
import org.llm4s.agent.events.AgentEvents
import org.llm4s.agent.graph.ThreadId
import org.llm4s.effect.cats.{ AgentIO, AgentStreamItem }
import upickle.default.{ read, write }

import java.util.UUID
import scala.util.Try

/** A sample: no authentication, and anyone who knows a thread id can continue that thread. */
final class Routes(agent: AgentIO[IO]) {

  private val Js = "ui/target/scala-3.7.1/chat-ui-fastopt/main.js"

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    case request @ GET -> Root =>
      StaticFile.fromPath(fs2.io.file.Path("ui/index.html"), Some(request)).getOrElseF(NotFound())

    case request @ GET -> Root / "main.js" =>
      StaticFile.fromPath(fs2.io.file.Path(Js), Some(request)).getOrElseF(NotFound())

    case request @ POST -> Root / "chat" =>
      request.as[String].flatMap { body =>
        Try(read[ChatRequest](body)).toOption.filter(_.message.trim.nonEmpty) match {
          case Some(chat) => Ok(events(chat))
          case None       => BadRequest("expected a non-blank message")
        }
      }
  }

  private def events(chat: ChatRequest): Stream[IO, ServerSentEvent] =
    Stream
      .eval(IO(chat.threadId.getOrElse(UUID.randomUUID().toString)))
      .flatMap { id =>
        agent.stream(ThreadId(id), chat.message).collect {
          case AgentStreamItem.Event(AgentEvents.TextDelta(d))       => ChatEvent.Delta(d.attempt, d.text)
          case AgentStreamItem.Event(AgentEvents.ToolCallStarted(t)) => ChatEvent.ToolCall(t.toolCallId.asString, t.tool)
          case AgentStreamItem.Done(_)                               => ChatEvent.Done(id)
        }
      }
      .handleErrorWith { error =>
        Stream.exec(IO(error.printStackTrace())) ++ Stream.emit(ChatEvent.Failed("the request failed"))
      }
      .map(event => ServerSentEvent(data = Some(write[ChatEvent](event))))
}
