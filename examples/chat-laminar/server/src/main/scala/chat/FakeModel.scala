package chat

import org.llm4s.llmconnect.model.{ ToolMessage, UserMessage }
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }

/** The offline model: a message starting with "count " calls the tool, anything else gets a fixed reply. */
object FakeModel {

  def apply(): ScriptedLLMClient =
    ScriptedLLMClient.respondingTo {
      case c if c.messages.last.isInstanceOf[ToolMessage] =>
        Reply.text(s"The tool says: ${c.messages.last.content}")
      case c if c.messages.last.isInstanceOf[UserMessage] && c.messages.last.content.startsWith("count ") =>
        val text = c.messages.last.content.stripPrefix("count ")
        Reply.toolCall("count_words", ujson.Obj("text" -> text).render())
      case _ => Reply.text("Hello from the fake model. Try: count one two three")
    }
}
