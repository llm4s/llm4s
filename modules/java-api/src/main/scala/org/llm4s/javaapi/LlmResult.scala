package org.llm4s.javaapi

import org.llm4s.error.LLMError
import org.llm4s.types.Result

import java.util.Optional
import java.util.concurrent.CompletableFuture
import java.util.function.{ Consumer, Function => JFunction }

/**
 * Java-friendly wrapper for [[org.llm4s.types.Result]], which is an
 * `Either[LLMError, A]`.
 *
 * Rather than requiring Java callers to deal with Scala's `Either`, `Option`,
 * or `Left`/`Right`, this class surfaces a familiar API modelled after
 * `java.util.Optional` and `CompletableFuture`.
 *
 * {{{
 * LlmResult<String> result = client.complete("What is 2+2?");
 * result.ifSuccess(System.out::println)
 *       .ifFailure(e -> System.err.println(e.getMessage()));
 * }}}
 */
final class LlmResult[A] private[javaapi] (token: FacadeToken, private val underlying: Result[A]) {

  FacadeToken.check(token, "LlmResult")

  /**
   * Returns `true` if this result holds a value, so [[get]] returns it without throwing. Exactly one of
   * `isSuccess` and [[isFailure]] is `true`.
   */
  def isSuccess: Boolean = underlying.isRight

  /**
   * Returns `true` if this result holds an error, so [[get]] throws [[LlmException]] and [[getError]] returns it.
   * Exactly one of [[isSuccess]] and `isFailure` is `true`.
   */
  def isFailure: Boolean = underlying.isLeft

  /** Returns the value on success, or throws [[LlmException]] on failure. */
  def get(): A = underlying match {
    case Right(v) => v
    case Left(e)  => throw new LlmException(e)
  }

  /**
   * Returns the value on success, or `null` on failure.
   *
   * Intended for reference types only (`String`, `Completion`, ...), which is
   * what every Java-facing API here returns. If `A` were ever a primitive
   * mapping (`int`, `boolean`), the failure case would yield `0`/`false`
   * instead of `null`, so prefer [[toOptional]] or [[isSuccess]] there.
   */
  def getOrNull(): A = underlying.getOrElse(null.asInstanceOf[A])

  /** Returns the [[LlmException]] on failure, or `null` on success. */
  def getError(): LlmException = underlying match {
    case Left(e)  => new LlmException(e)
    case Right(_) => null
  }

  /**
   * Invokes `action` with the value if this result is a success. Returns
   * `this` to allow chaining with [[ifFailure]].
   */
  def ifSuccess(action: Consumer[A]): LlmResult[A] = {
    underlying.foreach(action.accept)
    this
  }

  /**
   * Invokes `action` with the exception if this result is a failure. Returns
   * `this` to allow chaining with [[ifSuccess]].
   */
  def ifFailure(action: Consumer[LlmException]): LlmResult[A] = {
    underlying.left.foreach(e => action.accept(new LlmException(e)))
    this
  }

  /** Transforms the success value; failures pass through unchanged. */
  def map[B](f: JFunction[A, B]): LlmResult[B] =
    new LlmResult(FacadeToken.INSTANCE, underlying.map(a => f.apply(a)))

  /**
   * Transforms the success value with another result-producing function, without nesting results.
   * If this result is a failure, its error passes through unchanged and `f` is not called.
   */
  def flatMap[B](f: JFunction[A, LlmResult[B]]): LlmResult[B] =
    new LlmResult(FacadeToken.INSTANCE, underlying.flatMap(a => f.apply(a).underlying))

  /** Returns the success value, or `other` when this result is a failure. */
  def orElse(other: A): A = underlying.getOrElse(other)

  /**
   * Returns `Optional.of(value)` on success, `Optional.empty()` on failure, and also
   * `Optional.empty()` when the success value is `null` (never throws).
   */
  def toOptional: Optional[A] =
    underlying.fold(_ => Optional.empty[A](), v => Optional.ofNullable(v))

  /** Returns an already-completed `CompletableFuture` wrapping the result. */
  def toCompletableFuture: CompletableFuture[A] = {
    val cf = new CompletableFuture[A]()
    underlying match {
      case Right(v) => cf.complete(v)
      case Left(e)  => cf.completeExceptionally(new LlmException(e))
    }
    cf
  }
}

object LlmResult {

  /** A successful result holding `value`. */
  def success[A](value: A): LlmResult[A] = new LlmResult(FacadeToken.INSTANCE, Right(value))

  /** A failed result holding `error`. */
  def failure[A](error: LLMError): LlmResult[A] = new LlmResult(FacadeToken.INSTANCE, Left(error))
}
