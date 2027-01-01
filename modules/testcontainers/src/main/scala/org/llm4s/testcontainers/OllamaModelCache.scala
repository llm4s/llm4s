package org.llm4s.testcontainers

import org.llm4s.error.{ ConfigurationError, ProcessingError }
import org.llm4s.types.Result
import ujson.read

import java.io.IOException
import scala.util.Try

/**
 * Pure helpers for Ollama model caching, tag matching and `ollama pull` result handling.
 *
 * Kept separate from Docker lifecycle calls so every matching and error branch is unit-tested without a Docker daemon.
 */
private[testcontainers] object OllamaModelCache {

  /** Outcome of executing a command inside the Ollama container. */
  final case class ExecOutcome(exitCode: Int, stdout: String, stderr: String)

  /** Abstraction over `Container.execInContainer` for unit testing. */
  trait PullRunner {
    def exec(command: Seq[String]): ExecOutcome
  }

  /**
   * Normalises an Ollama model reference for exact comparison: an untagged name such as `"nomic-embed-text"`
   * becomes `"nomic-embed-text:latest"`.
   */
  def normalizeTag(model: String): String = {
    val trimmed    = model.trim
    val lastSlash  = trimmed.lastIndexOf('/')
    val afterSlash = if (lastSlash >= 0) trimmed.substring(lastSlash + 1) else trimmed
    if (afterSlash.contains(':')) trimmed else s"$trimmed:latest"
  }

  /**
   * Parses the JSON returned by `GET /api/tags` and returns true when `model` is already present.
   *
   * Matches exact normalized tags so `"llama3"` (`"llama3:latest"`) does not falsely match `"llama3.1:8b"`.
   * Malformed JSON returns `false` so the caller safely falls back to pulling.
   */
  def isModelPresent(tagsJson: String, model: String): Boolean = {
    val wanted = normalizeTag(model)
    Try {
      val root = read(tagsJson)
      root.obj.get("models") match {
        case Some(models) =>
          models.arr.exists { entry =>
            val obj     = entry.obj
            val byName  = obj.get("name").flatMap(_.strOpt).exists(n => normalizeTag(n) == wanted)
            val byModel = obj.get("model").flatMap(_.strOpt).exists(m => normalizeTag(m) == wanted)
            byName || byModel
          }
        case None => false
      }
    }.getOrElse(false)
  }

  /**
   * Pulls `model` via `runner`, returning a clear `Left` for blank names, non-zero exit codes, I/O errors or thread
   * interruption (restoring the interrupt flag).
   */
  def pull(model: String, runner: PullRunner): Result[Unit] =
    ContainerChecks.validateModel(model).flatMap { valid =>
      // scalafix:off DisableSyntax.NoKeywordCatch
      // InterruptedException is not NonFatal, so scala.util.Try would let it escape without restoring the flag.
      val attempt: Either[Throwable, ExecOutcome] =
        try Right(runner.exec(Seq("ollama", "pull", valid)))
        catch {
          case ex: InterruptedException => Left(ex)
          case ex: Throwable            => Left(ex)
        }
      // scalafix:on DisableSyntax.NoKeywordCatch
      attempt match {
        case Right(outcome) if outcome.exitCode == 0 =>
          Right(())
        case Right(outcome) =>
          val detail =
            Seq(outcome.stderr, outcome.stdout)
              .map(s => if (s == null) "" else s.trim)
              .find(_.nonEmpty)
              .getOrElse("no output from ollama pull")
          Left(
            ProcessingError(
              "ollama-container",
              s"Failed to pull Ollama model '$valid' (exit code ${outcome.exitCode}): $detail"
            )
          )
        case Left(_: InterruptedException) =>
          Thread.currentThread().interrupt()
          Left(ProcessingError("ollama-container", s"Interrupted while pulling Ollama model '$valid'"))
        case Left(ex: IOException) =>
          Left(
            ProcessingError(
              "ollama-container",
              s"I/O error while pulling Ollama model '$valid': ${Option(ex.getMessage).getOrElse(ex.getClass.getSimpleName)}"
            )
          )
        case Left(ex) =>
          Left(
            ConfigurationError(
              s"Failed to run 'ollama pull $valid': ${Option(ex.getMessage).getOrElse(ex.getClass.getSimpleName)}"
            )
          )
      }
    }
}
