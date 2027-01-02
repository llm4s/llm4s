package org.llm4s.effect.cats

import cats.effect.kernel.{ Async, Outcome, Resource }
import cats.effect.std.Dispatcher
import org.llm4s.annotation.Experimental
import org.llm4s.error.CancelledError
import org.llm4s.schema.{ SchemaOf, Tool }
import org.llm4s.toolapi.ToolFunction
import org.llm4s.types.Result
import upickle.default.{ ReadWriter, Reader }

import java.util.concurrent.CancellationException
import scala.concurrent.{ Await, Promise }
import scala.concurrent.duration.{ Duration, DurationInt }
import scala.util.{ Failure, Success, Try }

/**
 * Effectful tool builders for cats-effect (`llm4s-effect`).
 *
 * Uses [[org.llm4s.schema.SchemaOf]] and the same parameter validation and decoding as [[org.llm4s.schema.Tool.of]],
 * running `A => F[R]` handlers on the caller's cats-effect runtime via `Dispatcher[F]`. Cancelling the agent run
 * cancels the in-flight effect fiber and waits for its cleanup finalizers before propagating cancellation; failures
 * in `F` become tool errors that the model sees.
 */
@Experimental
object ToolIO {

  final private case class ToolFailure(detail: String) extends RuntimeException(detail)

  private val CancelWait = 5.seconds

  /**
   * Builds a [[ToolFunction]] whose handler returns `F[R]`, executed via `dispatcher`.
   *
   * Failures in `F` (`LLMException` surfaces `error.message`; other non-fatal throwables surface their message)
   * become tool handler errors returned to the model. Thread interruption cancels the running fiber via
   * `dispatcher`'s cancel callback and throws `InterruptedException` so the agent runtime treats the call as
   * cancelled rather than passing an error message to the model.
   */
  def of[F[_]: Async, A, R](name: String, description: String)(
    handler: A => F[R]
  )(using
    dispatcher: Dispatcher[F],
    schemaOf: SchemaOf[A],
    reader: Reader[A],
    writer: ReadWriter[R]
  ): Result[ToolFunction[R]] =
    Tool.withDecoded[A, R](name, description)((arguments, _) => runEffect(name, handler(arguments), dispatcher))

  /**
   * As [[of]], for handlers that return an explicit `Either[String, R]` domain refusal inside `F`.
   */
  def either[F[_], A, R](name: String, description: String)(
    handler: A => F[Either[String, R]]
  )(using
    F: Async[F],
    dispatcher: Dispatcher[F],
    schemaOf: SchemaOf[A],
    reader: Reader[A],
    writer: ReadWriter[R]
  ): Result[ToolFunction[R]] =
    of[F, A, R](name, description) { arguments =>
      F.flatMap(handler(arguments)) {
        case Right(value) => F.pure(value)
        case Left(reason) => F.raiseError(ToolFailure(reason))
      }
    }

  /**
   * Convenience [[Resource]] that allocates a parallel [[Dispatcher]] for `F` and builds the tool inside it.
   * Keep the resource open for as long as agents using the returned tool may invoke it.
   */
  def resource[F[_], A, R](name: String, description: String)(
    handler: A => F[R]
  )(using
    F: Async[F],
    schemaOf: SchemaOf[A],
    reader: Reader[A],
    writer: ReadWriter[R]
  ): Resource[F, ToolFunction[R]] =
    Dispatcher.parallel[F].evalMap { implicit dispatcher =>
      F.fromEither(of[F, A, R](name, description)(handler).left.map(LLMException(_)))
    }

  private def runEffect[F[_], R](name: String, effect: F[R], dispatcher: Dispatcher[F])(using
    F: Async[F]
  ): Either[String, R] = {
    if (Thread.currentThread().isInterrupted) throw new InterruptedException(s"Tool '$name' execution cancelled")

    val promise = Promise[Either[String, R]]()
    val (_, cancel) = dispatcher.unsafeToFutureCancelable(
      F.guaranteeCase(effect) {
        case Outcome.Succeeded(fa) => F.flatMap(fa)(value => F.delay { promise.trySuccess(Right(value)); () })
        case Outcome.Errored(t)    => F.delay { promise.tryFailure(t); () }
        case Outcome.Canceled() =>
          F.delay { promise.tryFailure(new CancellationException(s"Tool '$name' fiber canceled")); () }
      }
    )

    CancelledError.catchInterrupt(Try(Await.result(promise.future, Duration.Inf))) match {
      case Left(_) =>
        val cancelFuture = Try(cancel())
        cancelFuture.foreach(cf => CancelledError.catchInterrupt(Try(Await.result(cf, CancelWait))))
        Thread.currentThread().interrupt()
        throw new InterruptedException(s"Tool '$name' execution cancelled")
      case Right(Success(result)) => result
      case Right(Failure(t)) if CancelledError.isCancellation(t) || t.isInstanceOf[CancellationException] =>
        Thread.currentThread().interrupt()
        throw new InterruptedException(s"Tool '$name' execution cancelled")
      case Right(Failure(e: LLMException))  => Left(e.error.message)
      case Right(Failure(ToolFailure(msg))) => Left(msg)
      case Right(Failure(other))            => Left(describeError(other))
    }
  }

  private def describeError(t: Throwable): String =
    Option(t.getMessage).filter(_.nonEmpty).getOrElse(t.getClass.getSimpleName)
}
