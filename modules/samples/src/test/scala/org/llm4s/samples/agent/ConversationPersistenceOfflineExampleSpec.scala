package org.llm4s.samples.agent

import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.model.{ AssistantMessage, MessageRole, UserMessage }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class ConversationPersistenceOfflineExampleSpec extends AnyFlatSpec with Matchers {
  import ConversationPersistenceOfflineExample.{
    loadMessages,
    saveMessages,
    FirstAnswer,
    FirstQuestion,
    FirstThread,
    RestoredThread,
    SecondAnswer,
    SecondQuestion,
    Sessions
  }

  private val sessions: Sessions =
    ConversationPersistenceOfflineExample.run().fold(error => fail(error.formatted), identity)

  "ConversationPersistenceOfflineExample" should "save session 1's question and answer" in {
    sessions.saved shouldBe Vector(UserMessage(FirstQuestion), AssistantMessage(FirstAnswer))
  }

  it should "read back from JSON exactly the messages it saved" in {
    sessions.loaded shouldBe sessions.saved
    loadMessages(saveMessages(sessions.saved)) shouldBe Right(sessions.saved)
  }

  it should "refuse JSON that is not a list of messages" in {
    loadMessages("""{"not":"messages"}""").isLeft shouldBe true
  }

  it should "send session 2's model the first question and answer before the follow-up" in {
    sessions.secondRequest.filterNot(_.role == MessageRole.System) shouldBe Vector(
      UserMessage(FirstQuestion),
      AssistantMessage(FirstAnswer),
      UserMessage(SecondQuestion)
    )
  }

  it should "answer the follow-up on a new thread" in {
    sessions.first.threadId shouldBe FirstThread
    sessions.second.threadId shouldBe RestoredThread
    sessions.second.threadId should not be sessions.first.threadId
    sessions.second.answer shouldBe Some(SecondAnswer)
  }

  it should "refuse a history that holds a system message with a ValidationError" in {
    sessions.refusal match {
      case Left(error: ValidationError) => error.message should include("system messages are not imported")
      case other                        => fail(s"expected a ValidationError, got $other")
    }
  }
}
