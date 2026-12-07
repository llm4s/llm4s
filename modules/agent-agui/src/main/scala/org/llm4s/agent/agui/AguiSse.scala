package org.llm4s.agent.agui

import org.llm4s.annotation.Experimental

/**
 * AG-UI's SSE framing: each event one `data: <json>\n\n` frame, with no `event:` or `id:` line, as the protocol's
 * encoder writes it (`EventEncoder.encodeSSE`). The JSON is written on one line: a newline inside a string is
 * escaped, so a frame never breaks early.
 */
@Experimental
object AguiSse:

  /** The response's content type. */
  val ContentType: String = "text/event-stream"

  /** `event` as one SSE frame. */
  def frame(event: AguiEvent): String = s"data: ${ujson.write(event.toJson)}\n\n"
