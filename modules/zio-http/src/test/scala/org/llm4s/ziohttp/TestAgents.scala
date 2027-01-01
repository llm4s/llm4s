package org.llm4s.ziohttp

import org.llm4s.agent.{ AgentResult, AgentRun }
import org.llm4s.agent.graph.{ EventHandlers, EventType, InterruptId, RunConfig, ThreadId }
import org.llm4s.error.{ LLMError, ValidationError }
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }
import org.llm4s.zio.{ AgentStreamItem, AgentZ, LLMClientZ }
import zio.{ IO, Promise, ZIO }
import zio.stream.ZStream

import scala.concurrent.duration.*

/** The agents the specs serve: a real `AgentZ` over a scripted client, and two that no llm4s effect would produce. */
object TestAgents {

  /** An agent over `client`, streaming, as a `/chat/stream` route wants it. */
  def agentOver(client: ScriptedLLMClient): IO[LLMError, AgentZ] =
    LLMClientZ(client).agent("chat")(_.withStreaming())

  /** An `AgentZ` that dies with a plain exception, as no llm4s effect does. */
  object Failing extends Unsupported {
    override def run(query: String, config: RunConfig): IO[LLMError, AgentResult] =
      ZIO.die(new RuntimeException("boom"))
    override def stream(threadId: ThreadId, query: String, config: RunConfig): ZStream[Any, LLMError, AgentStreamItem] =
      ZStream.die(new IllegalStateException())
  }

  /**
   * An agent whose stream starts, then never ends: a run a client can walk away from. `started` is completed when the
   * stream begins, `stopped` when it is interrupted and its finaliser runs. The finaliser is around the whole stream,
   * not its second half: completing `started` inside it and then registering the finaliser leaves a window in which an
   * interrupt misses it.
   */
  def draining(started: Promise[Nothing, Unit], stopped: Promise[Nothing, Unit]): AgentZ = new Unsupported {
    override def stream(threadId: ThreadId, query: String, config: RunConfig): ZStream[Any, LLMError, AgentStreamItem] =
      (ZStream.fromZIO(started.succeed(()).unit).drain ++ ZStream.never).ensuring(stopped.succeed(()).unit)
  }

  /** An `AgentZ` whose stream is quiet for a while, then ends with a real result: a stream that owes a heartbeat. */
  object Slow extends Unsupported {
    override def stream(threadId: ThreadId, query: String, config: RunConfig): ZStream[Any, LLMError, AgentStreamItem] =
      ZStream.fromZIO(ZIO.sleep(zio.Duration.fromScala(200.millis))).drain ++ ZStream
        .fromZIO(agentOver(ScriptedLLMClient.always(Reply.text("late"))))
        .flatMap(_.stream(threadId, query, config))
  }

  trait Unsupported extends AgentZ {
    private def no[A]: IO[LLMError, A] = ZIO.fail(ValidationError("agent", "unsupported"))
    def run(query: String, config: RunConfig): IO[LLMError, AgentResult]                                         = no
    def continueConversation(previous: AgentResult, query: String, config: RunConfig): IO[LLMError, AgentResult] = no
    def recover(threadId: ThreadId, config: RunConfig): IO[LLMError, AgentResult]                                = no
    def abandon(threadId: ThreadId, reason: String, config: RunConfig): IO[LLMError, Unit]                       = no
    def resume(
      threadId: ThreadId,
      answers: Map[InterruptId, ujson.Value],
      config: RunConfig
    ): IO[LLMError, AgentResult] =
      no
    def stream(threadId: ThreadId, query: String, config: RunConfig): ZStream[Any, LLMError, AgentStreamItem] =
      ZStream.fromZIO(no)
    def streamResume(threadId: ThreadId, answers: Map[InterruptId, ujson.Value], config: RunConfig) =
      ZStream.fromZIO(no[AgentStreamItem])
    def streamRecover(threadId: ThreadId, config: RunConfig): ZStream[Any, LLMError, AgentStreamItem] =
      ZStream.fromZIO(no)
    def events[A](run: AgentRun, eventType: EventType[A]): ZStream[Any, LLMError, A]          = ZStream.fromZIO(no)
    def events[R](run: AgentRun, handlers: EventHandlers[R]): ZStream[Any, LLMError, R]       = ZStream.fromZIO(no)
    def nestedEvents[R](run: AgentRun, handlers: EventHandlers[R]): ZStream[Any, LLMError, R] = ZStream.fromZIO(no)
  }
}
