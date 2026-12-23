package org.llm4s.samples.zio

import org.llm4s.agent.AgentResult
import org.llm4s.agent.events.AgentEvents
import org.llm4s.agent.graph.{ CheckpointStatus, Checkpointer, GraphRuntime, InMemoryCheckpointer, ThreadId }
import org.llm4s.error.{ CancelledError, LLMError }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.{ Completion, CompletionOptions, Conversation, StreamedChunk }
import org.llm4s.samples.util.AgentResults
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }
import org.llm4s.types.Result
import org.llm4s.zio.{ AgentStreamItem, AgentZ, LLMClientZ }
import zio.{ Chunk, IO, UIO, ULayer, ZIO, ZIOAppDefault, ZLayer }

import java.util.concurrent.{ CountDownLatch, TimeUnit }
import java.util.concurrent.atomic.AtomicBoolean

/**
 * An agent turn as a ZStream with no API key or network: `LLMClientZ` over `llm4s-testkit`'s scripted client, which
 * streams its reply eight characters at a time. Text deltas print as they arrive, then the turn's result; a second
 * turn's stream is interrupted after its first delta, which cancels the run, and `recover` then completes the thread.
 *
 * To run: sbt "samples/runMain org.llm4s.samples.zio.AgentStreamZIOOfflineExample"
 */
object AgentStreamZIOOfflineExample extends ZIOAppDefault:

  val StreamThread: ThreadId = ThreadId("agent-stream-zio-offline")
  val Question               = "Explain monads in two sentences."
  val Answer =
    "A monad wraps a value in a context, such as a possible failure. " +
      "Its flatMap chains steps that each return such a value, so the context is carried for you."
  val FollowUp    = "And in four words?"
  val ShortAnswer = "Chained steps, context carried."

  /** The scripted replies of the first turn, the interrupted second turn and its recovery, in order. */
  def scripted: ScriptedLLMClient =
    ScriptedLLMClient.sequence(Reply.text(Answer), Reply.text(ShortAnswer), Reply.text(ShortAnswer)).withChunkSize(8)

  /** The `LLMClientZ` every turn of this sample uses: the scripted model, wrapped. */
  def layer(model: LLMClient): ULayer[LLMClientZ] = ZLayer.succeed(LLMClientZ(model))

  /**
   * A model that answers from `underlying`, except that the call after [[holdNextCall]] sends its first chunk and then
   * waits, as a slow model would, until the run is cancelled by interrupting its thread.
   */
  final class SlowOnceModel(underlying: ScriptedLLMClient) extends LLMClient:
    private val hold = new AtomicBoolean(false)

    def holdNextCall(): Unit = hold.set(true)

    def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] =
      underlying.complete(conversation, options)

    def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] =
      if hold.getAndSet(false) then
        CancelledError.attempt("slow-model.streamComplete") {
          underlying.streamComplete(conversation, options) { chunk =>
            onChunk(chunk)
            // until the run is cancelled; bounded, so a cancel that stops interrupting fails, not hangs
            val _ = new CountDownLatch(1).await(1, TimeUnit.MINUTES)
          }
        }
      else underlying.streamComplete(conversation, options)(onChunk)

    def contextWindow: Int     = underlying.contextWindow
    def reserveCompletion: Int = underlying.reserveCompletion

  /** The sample's agent: it streams the model's answer, and keeps its threads in `store`. */
  def agentOf(client: LLMClientZ, store: Checkpointer): IO[LLMError, AgentZ] =
    client.agent("agent-stream-zio-offline")(_.withRuntime(new GraphRuntime(store)).withStreaming())

  /** Streams one turn on [[StreamThread]], handing each text delta to `onDelta`; returns every item, in order. */
  def streamTurn(agent: AgentZ, query: String)(onDelta: String => UIO[Unit]): IO[LLMError, Chunk[AgentStreamItem]] =
    agent.stream(StreamThread, query).tap(printing(onDelta)).runCollect

  /** The text deltas among `items`, in order. */
  def deltas(items: Chunk[AgentStreamItem]): Chunk[String] =
    items.collect { case AgentStreamItem.Event(AgentEvents.TextDelta(d)) => d.text }

  /**
   * What the interrupted turn left: the deltas that arrived, the thread's status once the stream stopped, and the
   * result of recovering the thread.
   */
  final case class Interrupted(deltas: Chunk[String], status: Option[CheckpointStatus], recovered: AgentResult)

  /**
   * Streams [[FollowUp]] with the model held after its first chunk and stops the stream after the first delta, which
   * cancels the run. The thread is left `Running` - stopped before it completed - and `recover` completes it.
   */
  def interruptThenRecover(agent: AgentZ, model: SlowOnceModel, store: Checkpointer)(
    onDelta: String => UIO[Unit]
  ): IO[LLMError, Interrupted] =
    for
      _         <- ZIO.succeed(model.holdNextCall())
      items     <- agent.stream(StreamThread, FollowUp).tap(printing(onDelta)).takeUntil(isDelta).runCollect
      latest    <- ZIO.fromEither(store.latest(StreamThread))
      recovered <- agent.recover(StreamThread)
    yield Interrupted(deltas(items), latest.map(_.checkpoint.status), recovered)

  private def printing(onDelta: String => UIO[Unit])(item: AgentStreamItem): UIO[Unit] = item match
    case AgentStreamItem.Event(AgentEvents.TextDelta(d)) => onDelta(d.text)
    case _                                               => ZIO.unit

  private def isDelta(item: AgentStreamItem): Boolean = item match
    case AgentStreamItem.Event(AgentEvents.TextDelta(_)) => true
    case _                                               => false

  def run: ZIO[Any, Any, Any] =
    val store     = InMemoryCheckpointer()
    val model     = SlowOnceModel(scripted)
    val printText = (text: String) => ZIO.succeed(print(text))
    (for
      client <- ZIO.service[LLMClientZ]
      agent  <- agentOf(client, store)
      _      <- ZIO.succeed(println(s"> $Question"))
      items  <- streamTurn(agent, Question)(printText)
      _ <- ZIO.foreachDiscard(items.collect { case AgentStreamItem.Done(result) => result }) { result =>
        ZIO.succeed(println(s"\nDone: ${AgentResults.answerOrStatus(result)}"))
      }
      _           <- ZIO.succeed(println(s"\n> $FollowUp"))
      interrupted <- interruptThenRecover(agent, model, store)(printText)
      _ <- ZIO.succeed {
        println(s"\nStream stopped after ${interrupted.deltas.size} delta; the run was cancelled.")
        println(s"Latest checkpoint: ${interrupted.status.fold("none")(_.toString)} (left for recover)")
        println(s"Recovered: ${AgentResults.answerOrStatus(interrupted.recovered)}")
      }
    yield ()).provide(layer(model))
