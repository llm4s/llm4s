package org.llm4s.zio

import java.util.concurrent.CountDownLatch

import org.llm4s.agent.{ Agent, AgentBuilder }
import org.llm4s.config.Llm4sConfig
import org.llm4s.llmconnect.config.ProviderConfig
import org.llm4s.types.ProviderModelTypes.ProviderName
import org.llm4s.types.Result
import org.llm4s.error.{ CancelledError, LLMError }
import org.llm4s.llmconnect.{ LLMClient, LLMConnect }
import org.llm4s.llmconnect.model.{ Completion, CompletionOptions, Conversation, StreamedChunk }
import org.llm4s.toolapi.ObjectSchema
import zio.{ IO, Queue, Unsafe, ZIO, ZLayer }
import zio.stream.{ Take, ZStream }

/**
 * ZIO wrapper for [[org.llm4s.llmconnect.LLMClient LLMClient]].
 *
 * Blocking LLM calls are shifted to ZIO's blocking thread pool via
 * `ZIO.attemptBlockingInterrupt`, keeping the fiber executor free. Interrupting the fiber (or a
 * `timeout`) interrupts the provider thread, which is how llm4s providers are cancelled: they keep
 * the interrupt and return `Left(CancelledError)`. An exception thrown by a provider is a defect.
 * `LLMError` is used directly as the error channel type — no wrapping needed.
 */
trait LLMClientZ {

  def complete(
    conversation: Conversation,
    options: CompletionOptions = CompletionOptions()
  ): ZIO[Any, LLMError, Completion]

  /**
   * Sends the conversation with `schema` as the response format and returns the reply read into `A`, through
   * [[org.llm4s.llmconnect.LLMClient.completeStructured]]. Like [[complete]], the blocking call runs on
   * `ZIO.attemptBlockingInterrupt`, so interrupting the fiber interrupts the provider thread and the call's blocking
   * pool and interruption handling are kept.
   *
   * A reply that is not JSON, or does not read as `A`, fails with a `ValidationError` whose field is
   * `structured_output`; any other `LLMError` is the provider call's own error, unchanged.
   */
  def completeStructured[A](
    conversation: Conversation,
    schema: ObjectSchema[A],
    options: CompletionOptions = CompletionOptions()
  )(using upickle.default.Reader[A]): ZIO[Any, LLMError, A]

  /**
   * Streams chunks incrementally as a `ZStream`.
   *
   * The underlying blocking call runs on an interruptible blocking thread and pushes each chunk
   * into a bounded queue (backpressure: the provider thread blocks while the consumer lags).
   * Chunks are delivered as they arrive, not after the call completes. If the call fails
   * mid-stream, chunks already received are emitted first and the stream then fails with the
   * `LLMError`. Stopping consumption early (e.g. `take`) or interrupting the fiber interrupts
   * the blocking call.
   */
  def streamComplete(
    conversation: Conversation,
    options: CompletionOptions = CompletionOptions()
  ): ZStream[Any, LLMError, StreamedChunk]

  /**
   * Creates an [[AgentZ]] backed by this client: `Agent.builder(id, client)` with `configure`
   * applied. A builder that does not build fails with its `LLMError`.
   */
  def agent(id: String)(configure: AgentBuilder => AgentBuilder = identity): IO[LLMError, AgentZ]
}

object LLMClientZ {

  /** Wraps an already-constructed [[org.llm4s.llmconnect.LLMClient LLMClient]]. Does not manage its lifecycle. */
  def apply(underlying: LLMClient): LLMClientZ = new Impl(underlying)

  /**
   * Capacity of the bounded buffer between the provider thread and the consumer. This buffer
   * applies backpressure - a slow consumer stalls the producer, it never drops a chunk - so a
   * small size costs nothing.
   */
  private val StreamBufferSize = 64

  /**
   * ZLayer that acquires an [[org.llm4s.llmconnect.LLMClient LLMClient]] from the environment (via [[org.llm4s.config.Llm4sConfig Llm4sConfig]])
   * on the blocking thread pool and finalises it on scope exit.
   */
  val layer: ZLayer[Any, LLMError, LLMClientZ] = layerOf(Llm4sConfig.defaultProvider())

  /**
   * As [[layer]], for the provider section `llm4s.providers.<provider>` rather than the default (#3159), so an
   * application holds a client per configured provider: `LLMClientZ.layerFor(ProviderName("anthropic-main"))`.
   */
  def layerFor(provider: ProviderName): ZLayer[Any, LLMError, LLMClientZ] = layerOf(Llm4sConfig.provider(provider))

  private def layerOf(config: => Result[ProviderConfig]): ZLayer[Any, LLMError, LLMClientZ] =
    ZLayer.scoped {
      val acquireClient: ZIO[Any, LLMError, LLMClient] =
        ZIO.blocking {
          ZIO.fromEither {
            for {
              registry <- Llm4sConfig.modelRegistryService()
              config   <- config
              client   <- LLMConnect.getClient(config)(using registry)
            } yield client
          }
        }
      // Acquisition sits inside the bracket so an interruption cannot leak the client.
      ZIO
        .acquireRelease(acquireClient)(c => ZIO.attemptBlocking(c.close()).orDie)
        .map(LLMClientZ(_))
    }

  final private class Impl(underlying: LLMClient) extends LLMClientZ {

    def complete(
      conversation: Conversation,
      options: CompletionOptions = CompletionOptions()
    ): ZIO[Any, LLMError, Completion] =
      ZIO
        .attemptBlockingInterrupt(underlying.complete(conversation, options))
        .orDie
        .flatMap(ZIO.fromEither(_))

    def completeStructured[A](
      conversation: Conversation,
      schema: ObjectSchema[A],
      options: CompletionOptions
    )(using upickle.default.Reader[A]): ZIO[Any, LLMError, A] =
      ZIO
        .attemptBlockingInterrupt(underlying.completeStructured(conversation, schema, options))
        .orDie
        .flatMap(ZIO.fromEither(_))

    def streamComplete(
      conversation: Conversation,
      options: CompletionOptions = CompletionOptions()
    ): ZStream[Any, LLMError, StreamedChunk] =
      ZStream.unwrapScoped {
        for {
          queue <- Queue.bounded[Take[LLMError, StreamedChunk]](StreamBufferSize)
          rt    <- ZIO.runtime[Any]
          // Runs on a blocking thread. `onChunk` offers each chunk to the bounded queue and blocks
          // the provider thread while it is full (backpressure). The terminal Take is enqueued
          // after every chunk, so chunks received before an error precede it.
          _ <- ZIO
            .attemptBlockingInterrupt {
              underlying.streamComplete(
                conversation,
                options
              )(chunk =>
                Unsafe.unsafe { implicit u =>
                  // Not `rt.unsafe.run`: if this thread is interrupted while the offer is parked
                  // on a full queue, `run` throws and leaves the offer fiber suspended forever.
                  val offer = rt.unsafe.fork(queue.offer(Take.single(chunk)).unit)
                  val done  = new CountDownLatch(1)
                  offer.unsafe.addObserver(_ => done.countDown())
                  CancelledError.catchInterrupt(done.await()).left.foreach { e =>
                    rt.unsafe.fork(offer.interrupt)
                    throw e
                  }
                }
              )
            }
            .foldZIO(
              t => queue.offer(Take.die(t)),
              {
                case Right(_)  => queue.offer(Take.end)
                case Left(err) => queue.offer(Take.fail(err))
              }
            )
            // Scoped: the blocking thread is interrupted if the consumer stops early or fails.
            .forkScoped
        } yield ZStream.fromQueue(queue).flattenTake
      }

    def agent(id: String)(configure: AgentBuilder => AgentBuilder): IO[LLMError, AgentZ] =
      ZIO.attempt(configure(Agent.builder(id, underlying)).build()).orDie.flatMap(ZIO.fromEither(_)).map(AgentZ(_))
  }
}
