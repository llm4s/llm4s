package chat

import upickle.default.ReadWriter

/** `threadId` is empty for the first turn; send back the one from `Done` to follow up. */
final case class ChatRequest(message: String, threadId: Option[String] = None) derives ReadWriter

sealed trait ChatEvent derives ReadWriter
object ChatEvent {
  final case class Delta(attempt: Int, text: String)   extends ChatEvent
  final case class ToolCall(id: String, tool: String)  extends ChatEvent
  final case class Done(threadId: String)              extends ChatEvent
  final case class Failed(message: String)             extends ChatEvent
}
