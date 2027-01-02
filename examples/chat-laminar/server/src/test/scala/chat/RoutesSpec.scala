package chat

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import org.http4s.client.Client
import org.http4s.implicits.*
import org.http4s.{ Method, Request }
import org.llm4s.effect.cats.LLMClientIO
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import upickle.default.{ read, write }

class RoutesSpec extends AnyFlatSpec with Matchers {

  "POST /chat" should "stream a reply and keep the conversation for a follow-up" in {
    val model = ScriptedLLMClient.always(Reply.text("hello"))
    val agent = LLMClientIO[IO](model).agent("test")(_.withStreaming()).unsafeRunSync()
    val http  = Client.fromHttpApp(new Routes(agent).routes.orNotFound)

    def send(chat: ChatRequest): List[ChatEvent] =
      http
        .expect[String](Request[IO](Method.POST, uri"/chat").withEntity(write(chat)))
        .unsafeRunSync()
        .linesIterator
        .filter(_.startsWith("data:"))
        .map(line => read[ChatEvent](line.drop(5).trim))
        .toList

    val threadId = send(ChatRequest("first question")).collectFirst { case ChatEvent.Done(id) => id }.get
    send(ChatRequest("second question", Some(threadId))) should contain(ChatEvent.Done(threadId))
    model.calls.last.conversation.messages.map(_.content) should contain("first question")
  }

  it should "report a tool call and answer with the tool's result" in {
    val tools = Tools.registry.fold(e => fail(e.message), identity)
    val agent = LLMClientIO[IO](FakeModel()).agent("test")(_.withStreaming().withTools(tools)).unsafeRunSync()
    val http  = Client.fromHttpApp(new Routes(agent).routes.orNotFound)
    val body = http
      .expect[String](Request[IO](Method.POST, uri"/chat").withEntity(write(ChatRequest("count one two three"))))
      .unsafeRunSync()

    body should include("count_words")
    val reply = body.linesIterator
      .filter(_.startsWith("data:"))
      .map(line => read[ChatEvent](line.drop(5).trim))
      .collect { case ChatEvent.Delta(_, text) => text }
      .mkString
    reply shouldBe "The tool says: 3 words"
  }
}
