package org.llm4s.zio

import org.llm4s.annotation.Experimental
import org.llm4s.error.{ CancelledError, LLMError, ValidationError }
import org.llm4s.schema.{ SchemaOf, Tool }
import org.llm4s.toolapi.ToolFunction
import org.llm4s.types.Result
import upickle.default.{ ReadWriter, Reader }
import zio.{ Cause, Exit, Runtime, Unsafe, ZIO }

import scala.concurrent.Await
import scala.concurrent.duration.{ Duration, DurationInt }
import scala.util.{ Failure, Success, Try }

/**
 * Formats a typed failure `E` from a [[ToolZ]] handler into the error string shown to the model.
 */
@Experimental
trait ToolErrorRenderer[-E] {
  def render(error: E): String
}

@Experimental
object ToolErrorRenderer {
  given ToolErrorRenderer[String] with {
    def render(error: String): String = error
  }

  given ToolErrorRenderer[LLMError] with {
    def render(error: LLMError): String = error.message
  }

  given ToolErrorRenderer[Throwable] with {
    def render(error: Throwable): String =
      Option(error.getMessage).filter(_.nonEmpty).getOrElse(error.getClass.getSimpleName)
  }

  given ToolErrorRenderer[Nothing] with {
    def render(error: Nothing): String = ""
  }
}

/**
 * Effectful tool builders for ZIO (`llm4s-zio`).
 *
 * Uses [[org.llm4s.schema.SchemaOf]] and the same parameter validation and decoding as [[org.llm4s.schema.Tool.of]],
 * running `A => ZIO[R, E, B]` handlers on the captured ZIO `Runtime[R]` (preserving services in `R`, `FiberRef` context
 * and thread pools). Interrupting the agent run interrupts the in-flight ZIO fiber and waits for its cleanup
 * finalizers before propagating cancellation; typed errors `E` become tool errors that the model sees.
 */
@Experimental
object ToolZ {

  private val CancelWait = 5.seconds

  /**
   * Captures the current ZIO `Runtime[R]` and builds a [[ToolFunction]] whose handler returns `ZIO[R, E, B]`.
   */
  def of[R, E, A, B](name: String, description: String)(
    handler: A => ZIO[R, E, B]
  )(using
    renderer: ToolErrorRenderer[E],
    schemaOf: SchemaOf[A],
    reader: Reader[A],
    writer: ReadWriter[B]
  ): ZIO[R, ValidationError, ToolFunction[B]] =
    ZIO.runtime[R].flatMap { runtime =>
      ZIO.fromEither(fromRuntime(name, description, runtime)(handler).left.map {
        case err: ValidationError => err
        case other                => ValidationError.invalid("tool", other.message)
      })
    }

  /**
   * Builds a [[ToolFunction]] from a `ZIO[R, E, B]` handler using an explicit `runtime`.
   */
  def fromRuntime[R, E, A, B](name: String, description: String, runtime: Runtime[R])(
    handler: A => ZIO[R, E, B]
  )(using
    renderer: ToolErrorRenderer[E],
    schemaOf: SchemaOf[A],
    reader: Reader[A],
    writer: ReadWriter[B]
  ): Result[ToolFunction[B]] =
    Tool.withDecoded[A, B](name, description) { (arguments, _) =>
      runEffect(name, handler(arguments), runtime, renderer)
    }

  private def runEffect[R, E, B](
    name: String,
    effect: ZIO[R, E, B],
    runtime: Runtime[R],
    renderer: ToolErrorRenderer[E]
  ): Either[String, B] = {
    if (Thread.currentThread().isInterrupted) throw new InterruptedException(s"Tool '$name' execution cancelled")

    val future = Unsafe.unsafe(implicit unsafe => runtime.unsafe.runToFuture(effect.exit))

    CancelledError.catchInterrupt(Try(Await.result(future, Duration.Inf))) match {
      case Left(_) =>
        val cancelFuture = Try(future.cancel())
        cancelFuture.foreach(cf => CancelledError.catchInterrupt(Try(Await.result(cf, CancelWait))))
        Thread.currentThread().interrupt()
        throw new InterruptedException(s"Tool '$name' execution cancelled")
      case Right(Success(Exit.Success(value))) => Right(value)
      case Right(Success(Exit.Failure(cause))) => renderCause(name, cause, renderer)
      case Right(Failure(t)) if CancelledError.isCancellation(t) =>
        Thread.currentThread().interrupt()
        throw new InterruptedException(s"Tool '$name' execution cancelled")
      case Right(Failure(other)) => Left(describeThrowable(other))
    }
  }

  private def renderCause[E, B](name: String, cause: Cause[E], renderer: ToolErrorRenderer[E]): Either[String, B] =
    if (cause.isInterruptedOnly) {
      Thread.currentThread().interrupt()
      throw new InterruptedException(s"Tool '$name' execution cancelled")
    } else
      cause.failureOption match {
        case Some(err) => Left(renderer.render(err))
        case None =>
          cause.dieOption match {
            case Some(t) if CancelledError.isCancellation(t) =>
              Thread.currentThread().interrupt()
              throw new InterruptedException(s"Tool '$name' execution cancelled")
            case Some(t) => Left(describeThrowable(t))
            case None    => Left(cause.prettyPrint)
          }
      }

  private def describeThrowable(t: Throwable): String =
    Option(t.getMessage).filter(_.nonEmpty).getOrElse(t.getClass.getSimpleName)
}
