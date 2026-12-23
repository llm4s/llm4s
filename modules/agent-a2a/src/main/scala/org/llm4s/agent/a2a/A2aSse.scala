package org.llm4s.agent.a2a

import org.llm4s.annotation.Experimental

/** Server-Sent Events framing for a streamed [[A2aReply.Events]] reply. */
@Experimental
object A2aSse:

  /** The response's content type. */
  val ContentType: String = "text/event-stream"

  /** One SSE frame carrying `json`, a JSON-RPC response written on one line: `data: <json>` and a blank line. */
  def frame(json: String): String = s"data: $json\n\n"
