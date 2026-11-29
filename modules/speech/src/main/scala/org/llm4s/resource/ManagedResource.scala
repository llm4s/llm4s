package org.llm4s.resource

import org.llm4s.types.Result
import scala.util.Try
import org.llm4s.syntax.toResult

/**
 * A resource acquired and released around a computation, returning `Result` throughout.
 * Used by `llm4s-speech`'s audio I/O.
 */
trait ManagedResource[R] {

  /**
   * Acquire the resource
   */
  def acquire(): Result[R]

  /**
   * Release the resource safely
   */
  def release(resource: R): Result[Unit]

  /**
   * Use the resource with automatic cleanup. The resource is released however `f` ends - with a value, a `Left`, an
   * exception, or an `InterruptedException` or other fatal throwable, which `Try` does not catch and which is
   * rethrown after the release (#3145), so a temporary file is not left behind by a cancelled call.
   */
  def use[A](f: R => Result[A]): Result[A] =
    acquire().flatMap { resource =>
      var released: Result[Unit] = Right(())
      val result: Result[A] =
        scala.util.Using.resource(new AutoCloseable { def close(): Unit = released = release(resource) })(_ =>
          Try(f(resource)).toResult.flatMap(identity)
        )
      released.flatMap(_ => result)
    }
}

object ManagedResource {

  /**
   * Create a managed resource from acquire/release functions
   */
  def apply[R](
    acquireF: () => Result[R],
    releaseF: R => Result[Unit]
  ): ManagedResource[R] = new ManagedResource[R] {
    def acquire(): Result[R]               = acquireF()
    def release(resource: R): Result[Unit] = releaseF(resource)
  }

  /**
   * Create a managed resource from acquire/release functions with Try
   */
  def fromTry[R](
    acquireF: () => Try[R],
    releaseF: R => Try[Unit]
  ): ManagedResource[R] = new ManagedResource[R] {
    def acquire(): Result[R]               = acquireF().toResult
    def release(resource: R): Result[Unit] = releaseF(resource).toResult
  }

  /**
   * Managed FileOutputStream
   */
  def fileOutputStream(path: java.nio.file.Path): ManagedResource[java.io.FileOutputStream] =
    fromTry(
      () => Try(new java.io.FileOutputStream(path.toFile)),
      (fos: java.io.FileOutputStream) => Try(fos.close())
    )

  /**
   * Managed AudioInputStream for speech processing
   */
  def audioInputStream(
    data: Array[Byte],
    format: javax.sound.sampled.AudioFormat
  ): ManagedResource[javax.sound.sampled.AudioInputStream] =
    fromTry(
      () =>
        Try {
          val bais = new java.io.ByteArrayInputStream(data)
          new javax.sound.sampled.AudioInputStream(bais, format, data.length / format.getFrameSize)
        },
      (ais: javax.sound.sampled.AudioInputStream) => Try(ais.close())
    )

  /**
   * Managed temporary file that gets deleted on release
   */
  def tempFile(prefix: String, suffix: String): ManagedResource[java.nio.file.Path] =
    fromTry(
      () => Try(java.nio.file.Files.createTempFile(prefix, suffix)),
      (path: java.nio.file.Path) => Try(java.nio.file.Files.deleteIfExists(path)).map(_ => ())
    )

}
