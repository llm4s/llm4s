package org.llm4s.agent.a2a

import org.llm4s.annotation.Experimental

/**
 * What a transport sends back for one A2A request: a single JSON-RPC response, or a stream of them.
 *
 * A JSON-RPC error is a [[A2aReply.Single]] reply too, with HTTP status 200, as JSON-RPC over HTTP has it.
 */
@Experimental
enum A2aReply:

  /** One JSON-RPC response (`application/json`). */
  case Single(json: String)

  /**
   * A streamed reply (`text/event-stream`, framed with [[A2aSse.frame]]): calling `write` runs the task and passes
   * each JSON-RPC response to its argument, in order, on one thread at a time, returning once the last has been
   * passed. If the argument throws (the client went away), the task's run is cancelled and nothing more is written.
   */
  case Events(write: (String => Unit) => Unit)
