package org.llm4s.ziohttp

import org.llm4s.agent.Agent
import org.llm4s.agent.agui.{ AguiEvent, AguiInput, AguiOptions, AguiRun, AguiScope, AguiSse }
import zio.{ Duration, ZIO }
import zio.stream.ZStream

import java.util.concurrent.{ LinkedBlockingQueue, TimeUnit }

/**
 * The run of `POST /agent/run` as server-sent events, used by [[AgentRunRoutes]].
 *
 * `AguiRun.stream` writes each event from a thread of its own and returns when the run has ended, so the bridge here
 * is a queue between that thread and the response: the run's writer puts, the response stream takes, and a take that
 * waits longer than `heartbeat` writes the same keep-alive comment [[ChatEvents]] sends. The stream ends on the
 * sentinel the run's thread puts after its terminal event, so the response ends with exactly one terminal event and
 * never before it.
 *
 * A client that has gone away interrupts the response stream, which interrupts the run's thread: that is how
 * [[org.llm4s.agent.agui.AguiRun]] learns to cancel the run, and the scope's release waits for it, so no thread of the
 * run outlives the response.
 */
private[ziohttp] object AgentRunEvents {

  /** The heartbeat: an SSE comment, which an `EventSource` ignores. */
  val KeepAlive: String = ChatEvents.KeepAlive

  /**
   * Events held between the run's writer and the response stream, the same buffer `AgentZ.stream` keeps. A client
   * slower than this makes the writer wait, which is `AguiRun`'s own contract for a slow client: the run is never
   * cancelled for it.
   */
  private val Capacity = 256

  /** What the run's thread puts once `AguiRun.stream` has returned, behind its terminal event. */
  private val End: Option[AguiEvent] = None

  /** The run of `input` on `agent` as SSE frames, with a keep-alive comment every `heartbeat`. */
  def stream(
    agent: Agent,
    input: AguiInput,
    scope: AguiScope,
    options: AguiOptions,
    heartbeat: Duration
  ): ZStream[Any, Nothing, String] =
    ZStream.unwrapScoped {
      for {
        queue <- ZIO.succeed(new LinkedBlockingQueue[Option[AguiEvent]](Capacity))
        // The run blocks its own thread: forking it here is what lets the response stream frames as they come, and
        // interrupting this fiber (a client that went away) interrupts that thread, which cancels the run.
        _ <- ZIO
               .attemptBlockingInterrupt {
                 try AguiRun.stream(agent, input, scope, options)(event => queue.put(Some(event)))
                 finally queue.put(End)
               }
               .forkScoped
      } yield frames(queue, heartbeat)
    }

  /** The frames the queue holds, a keep-alive while it is empty, ending at the run's sentinel. */
  private def frames(
    queue: LinkedBlockingQueue[Option[AguiEvent]],
    heartbeat: Duration
  ): ZStream[Any, Nothing, String] =
    ZStream.repeatZIOOption {
      ZIO
        .attemptBlockingInterrupt(Option(queue.poll(heartbeat.toMillis, TimeUnit.MILLISECONDS)))
        .orDie
        .flatMap {
          case None          => ZIO.succeed(KeepAlive)
          case Some(None)    => ZIO.fail(None)
          case Some(Some(e)) => ZIO.succeed(AguiSse.frame(e))
        }
    }
}
