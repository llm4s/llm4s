package org.llm4s.agent.graph.toolloop

import org.llm4s.error.{ LLMError, UnsupportedContentPartError }
import org.llm4s.llmconnect.model.{ ContentPart, Message, ToolMessage, UserMessage }

/**
 * Media a tool returned, re-sent for a provider whose tool results take text only (#3141).
 *
 * OpenAI, Azure, openai-compatible, Gemini, Vertex AI, Ollama and watsonx carry text only in a tool result. A tool
 * that returned an image used to wedge its thread: the result was committed, then every later model call - and
 * `recover`, which replays the same history - failed with an `UnsupportedContentPartError` for the tool role. The
 * model step now answers that error by sending the conversation again with each run of tool results reduced to their
 * text (each media part named in place) and followed by one user turn holding their media, labelled by tool call:
 * what Anthropic and Bedrock do for a result they cannot pair. The thread's stored messages are not changed, so a
 * provider that carries media in tool results still gets them there.
 */
private[agent] object ToolMedia {

  /** Whether `error` is a provider refusing a part in a tool result: the case [[asUserTurns]] can fix. */
  def refusesToolMedia(error: LLMError): Boolean = error match {
    case e: UnsupportedContentPartError => e.role == "tool"
    case _                              => false
  }

  private def isMedia(part: ContentPart): Boolean = part match {
    case ContentPart.Text(_) => false
    case _                   => true
  }

  /** `messages` with every tool result's media moved into a user turn after its run of tool results. */
  def asUserTurns(messages: Vector[Message]): Vector[Message] = {
    val out = Vector.newBuilder[Message]
    @scala.annotation.tailrec
    def loop(rest: Vector[Message]): Unit =
      rest.headOption match {
        case None => ()
        case Some(_: ToolMessage) =>
          val (run, after) = rest.span(_.isInstanceOf[ToolMessage])
          val tools        = run.collect { case tm: ToolMessage => tm }
          tools.foreach { tm =>
            if (tm.parts.exists(isMedia)) {
              val text = tm.parts.map {
                case ContentPart.Text(t) => t
                case other               => s"[${other.kind}: attached in the next user message]"
              }
              out += tm.withParts(Vector(ContentPart.Text(text.mkString("\n"))))
            } else out += tm
          }
          val media = tools.filter(_.parts.exists(isMedia)).flatMap { tm =>
            ContentPart.Text(s"Media returned by tool call ${tm.toolCallId.asString}:") +: tm.parts.filter(isMedia)
          }
          if (media.nonEmpty) out += UserMessage(media)
          loop(after)
        case Some(other) =>
          out += other
          loop(rest.tail)
      }
    loop(messages)
    out.result()
  }
}
