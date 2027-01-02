package chat

import com.raquo.laminar.api.L.*
import org.scalajs.dom
import upickle.default.{ read, write }

import scala.scalajs.js
import scala.scalajs.js.Thenable.Implicits.*
import scala.concurrent.Future
import scala.concurrent.ExecutionContext.Implicits.global

object Main {

  private val transcript = Var(Vector.empty[(String, String)])
  private val draft      = Var("")
  private val busy       = Var(false)
  private var threadId   = Option.empty[String]
  private var attempt    = 0

  def main(args: Array[String]): Unit = {
    renderOnDomContentLoaded(
      dom.document.getElementById("app"),
      div(
        children <-- transcript.signal.map(_.map { case (who, text) => p(b(who + ": "), text) }),
        form(
          onSubmit.preventDefault --> { _ => send() },
          input(controlled(value <-- draft.signal, onInput.mapToValue --> draft.writer)),
          button(typ := "submit", disabled <-- busy.signal, "Send")
        )
      )
    )
    ()
  }

  private def send(): Unit = {
    val message = draft.now().trim
    if (message.nonEmpty && !busy.now()) {
      busy.set(true)
      draft.set("")
      attempt = 0
      transcript.update(_ :+ ("You" -> message) :+ ("Agent" -> ""))
      val init = js.Dynamic
        .literal(method = "POST", body = write(ChatRequest(message, threadId)))
        .asInstanceOf[dom.RequestInit]
      dom
        .fetch("/chat", init)
        .flatMap { response =>
          if (response.ok) consume(response.body.getReader(), js.Dynamic.newInstance(js.Dynamic.global.TextDecoder)(), "")
          else Future.failed(new RuntimeException(s"HTTP ${response.status}"))
        }
        .recover { case e => append(s" [${e.getMessage}]") }
        .foreach(_ => busy.set(false))
    }
  }

  private def consume(
    reader: dom.ReadableStreamReader[js.typedarray.Uint8Array],
    decoder: js.Dynamic,
    buffer: String
  ): Future[Unit] =
    reader.read().toFuture.flatMap { chunk =>
      if (chunk.done) Future.unit
      else {
        val text  = buffer + decoder.decode(chunk.value, js.Dynamic.literal(stream = true)).asInstanceOf[String]
        val lines = text.split("\n", -1)
        lines.init.filter(_.startsWith("data:")).foreach(line => handle(read[ChatEvent](line.drop(5).trim)))
        consume(reader, decoder, lines.last)
      }
    }

  private def handle(event: ChatEvent): Unit = event match {
    case ChatEvent.Delta(n, text) =>
      // A new attempt replaces the text of the one that was retried.
      if (n != attempt) { attempt = n; replace(_ => text) }
      else append(text)
    case ChatEvent.ToolCall(_, tool) => append(s" [calling $tool] ")
    case ChatEvent.Done(id)          => threadId = Some(id)
    case ChatEvent.Failed(reason)    => append(s" [$reason]")
  }

  private def append(text: String): Unit = replace(_ + text)

  private def replace(f: String => String): Unit =
    transcript.update(all => all.init :+ (all.last._1 -> f(all.last._2)))
}
