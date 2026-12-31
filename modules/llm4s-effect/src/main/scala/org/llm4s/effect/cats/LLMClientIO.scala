package org.llm4s.effect.cats

import cats.effect.kernel.{ Async, Resource }
import cats.effect.std.{ Dispatcher, Queue }
import cats.syntax.applicativeError.*
import cats.syntax.flatMap.*
import fs2.Stream
import org.llm4s.agent.{ Agent, AgentBuilder }
import org.llm4s.config.Llm4sConfig
import org.llm4s.llmconnect.config.ProviderConfig
import org.llm4s.types.ProviderModelTypes.ProviderName
import org.llm4s.types.Result
import org.llm4s.llmconnect.{ LLMClient, LLMConnect }
import org.llm4s.llmconnect.model.{ Completion, CompletionOptions, Conversation, StreamedChunk }
import org.llm4s.toolapi.ObjectSchema

/**
 * cats-effect wrapper for [[org.llm4s.llmconnect.LLMClient LLMClient]].
 *
 * All blocking LLM calls are shifted to the blocking thread pool via
 * `Async[F].interruptible`, keeping the compute pool free for fibers. Cancelling the fiber (or a
 * `timeout`) interrupts the provider thread, which is how llm4s providers are cancelled: they keep
 * the interrupt and return `Left(CancelledError)`.
 * `LLMError` values are surfaced as [[LLMException]] in the `F` error channel.
 */
trait LLMClientIO[F[_]] {

  def complete(
    conversation: Conversation,
    options: CompletionOptions = CompletionOptions()
  ): F[Completion]

  /**
   * Sends the conversation with `schema` as the response format and returns the reply read into `A`, through
   * [[org.llm4s.llmconnect.LLMClient.completeStructured]]. Like [[complete]], the blocking call runs on an
   * interruptible blocking thread, so cancelling the fiber interrupts the provider thread and the call's blocking
   * pool and cancellation handling are kept.
   *
   * A reply that is not JSON, or does not read as `A`, raises [[LLMException]] whose `error` is a
   * `ValidationError` with field `structured_output`; any other `Left` is the provider call's own error, raised
   * unchanged.
   */
  def completeStructured[A](
    conversation: Conversation,
    schema: ObjectSchema[A],
    options: CompletionOptions = CompletionOptions()
  )(using upickle.default.Reader[A]): F[A]

  /**
   * Streams chunks incrementally as an fs2 `Stream`.
   *
   * The underlying blocking call runs on an interruptible blocking thread and pushes each chunk
   * into a bounded queue (backpressure: the provider thread blocks while the consumer lags).
   * Chunks are delivered as they arrive, not after the call completes. If the call fails
   * mid-stream, chunks already received are emitted first and the stream then fails with
   * [[LLMException]]. Stopping consumption early (e.g. `take`) or cancelling the fiber
   * interrupts the blocking call.
   */
  def streamComplete(
    conversation: Conversation,
    options: CompletionOptions = CompletionOptions()
  ): Stream[F, StreamedChunk]

  /**
   * Creates an [[AgentIO]] backed by this client: `Agent.builder(id, client)` with `configure`
   * applied. A builder that does not build is raised as [[LLMException]].
   */
  def agent(id: String)(configure: AgentBuilder => AgentBuilder = identity): F[AgentIO[F]]
}

object LLMClientIO {

  /**
   * Capacity of the bounded buffer between the provider thread and the consumer. This buffer
   * applies backpressure - a slow consumer stalls the producer, it never drops a chunk - so a
   * small size costs nothing.
   */
  private val StreamBufferSize = 64

  /** Wraps an already-constructed [[org.llm4s.llmconnect.LLMClient LLMClient]]. Does not manage its lifecycle. */
  def apply[F[_]: Async](underlying: LLMClient): LLMClientIO[F] =
    new Impl[F](underlying)

  /**
   * Creates a `Resource` that acquires an [[org.llm4s.llmconnect.LLMClient LLMClient]] from the environment
   * (via [[org.llm4s.config.Llm4sConfig Llm4sConfig]]) on the blocking thread pool and releases it on scope exit.
   */
  def resource[F[_]](using F: Async[F]): Resource[F, LLMClientIO[F]] =
    resourceOf(Llm4sConfig.defaultProvider())

  /**
   * As [[resource]], for the provider section `llm4s.providers.<provider>` rather than the default (#3159), so an
   * application holds a client per configured provider: `LLMClientIO.resourceFor[IO](ProviderName("anthropic-main"))`.
   */
  def resourceFor[F[_]](provider: ProviderName)(using F: Async[F]): Resource[F, LLMClientIO[F]] =
    resourceOf(Llm4sConfig.provider(provider))

  private def resourceOf[F[_]](config: => Result[ProviderConfig])(using F: Async[F]): Resource[F, LLMClientIO[F]] =
    Resource
      .fromAutoCloseable {
        F.blocking {
          for {
            registry <- Llm4sConfig.modelRegistryService()
            config   <- config
            client   <- LLMConnect.getClient(config)(using registry)
          } yield client
        }.flatMap {
          case Right(client) => F.pure(client)
          case Left(err)     => F.raiseError(new LLMException(err))
        }
      }
      .map(apply[F])

  final private class Impl[F[_]](underlying: LLMClient)(using F: Async[F]) extends LLMClientIO[F] {

    def complete(
      conversation: Conversation,
      options: CompletionOptions = CompletionOptions()
    ): F[Completion] =
      F.interruptible(underlying.complete(conversation, options)).flatMap {
        case Right(c) => F.pure(c)
        case Left(e)  => F.raiseError(new LLMException(e))
      }

    def completeStructured[A](
      conversation: Conversation,
      schema: ObjectSchema[A],
      options: CompletionOptions
    )(using upickle.default.Reader[A]): F[A] =
      F.interruptible(underlying.completeStructured(conversation, schema, options)).flatMap {
        case Right(a) => F.pure(a)
        case Left(e)  => F.raiseError(new LLMException(e))
      }

    def streamComplete(
      conversation: Conversation,
      options: CompletionOptions = CompletionOptions()
    ): Stream[F, StreamedChunk] =
      Stream.eval(Queue.bounded[F, Option[Either[Throwable, StreamedChunk]]](StreamBufferSize)).flatMap { queue =>
        Stream.resource(Dispatcher.sequential[F]).flatMap { dispatcher =>
          // Runs on a blocking thread. `onChunk` offers each chunk to the bounded queue and blocks
          // the provider thread while the queue is full (backpressure). The terminal element is
          // enqueued after every chunk, so chunks received before an error precede it.
          val producer: F[Unit] =
            F.interruptible {
              underlying.streamComplete(
                conversation,
                options
              )(chunk => dispatcher.unsafeRunSync(queue.offer(Some(Right(chunk)))))
            }.attempt
              .flatMap { outcome =>
                val terminal: Option[Throwable] = outcome match {
                  case Right(Right(_))  => None
                  case Right(Left(err)) => Some(new LLMException(err))
                  case Left(t)          => Some(t)
                }
                terminal.fold(F.unit)(t => queue.offer(Some(Left(t)))) >> queue.offer(None)
              }

          // `concurrently` cancels the producer (interrupting the blocking thread) when the
          // consumer stops early, fails, or is cancelled. The limit bounds each pull: without one it keeps taking while
          // the provider keeps offering, each take freeing a slot, so the queue would not hold the provider back.
          Stream
            .fromQueueNoneTerminated(queue, StreamBufferSize)
            .flatMap {
              case Right(chunk) => Stream.emit(chunk)
              case Left(t)      => Stream.raiseError[F](t)
            }
            .concurrently(Stream.eval(producer))
        }
      }

    def agent(id: String)(configure: AgentBuilder => AgentBuilder): F[AgentIO[F]] =
      F.delay(configure(Agent.builder(id, underlying)).build()).flatMap {
        case Right(built) => F.pure(AgentIO[F](built))
        case Left(e)      => F.raiseError(new LLMException(e))
      }
  }
}
