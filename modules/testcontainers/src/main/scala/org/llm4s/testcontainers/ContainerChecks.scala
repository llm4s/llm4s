package org.llm4s.testcontainers

import org.llm4s.error.ConfigurationError
import org.llm4s.types.Result
import org.testcontainers.utility.DockerImageName

import scala.util.Try

/**
 * Shared validation helpers for `llm4s-testcontainers`.
 *
 * Rejects blank or malformed image tags, blank names and access to a container that is not running with clear,
 * actionable messages.
 */
private[testcontainers] object ContainerChecks {

  /** Rejects a blank value or one containing whitespace or control characters. */
  def requireToken(label: String, value: String): String = {
    if (value == null || value.trim.isEmpty)
      throw new IllegalArgumentException(s"$label must not be blank")
    if (value.exists(c => c.isWhitespace || c.isControl))
      throw new IllegalArgumentException(s"$label must not contain whitespace or control characters: '$value'")
    value
  }

  /** Rejects a blank value. */
  def requireNonBlank(label: String, value: String): String = {
    if (value == null || value.trim.isEmpty)
      throw new IllegalArgumentException(s"$label must not be blank")
    value.trim
  }

  /** Validates a model name, returning a `Result` instead of throwing. */
  def validateModel(model: String): Result[String] =
    if (model == null || model.trim.isEmpty)
      Left(ConfigurationError("Model name must not be blank"))
    else if (model.exists(c => c.isWhitespace || c.isControl))
      Left(ConfigurationError(s"Model name must not contain whitespace or control characters: '$model'"))
    else
      Right(model)

  /**
   * Parses `image` into a [[DockerImageName]] and marks it as compatible with `compatibleWith` so mirrors, custom
   * tags and digest-pinned images work with Testcontainers' typed container subclasses.
   */
  def parseImage(image: String, compatibleWith: String): DockerImageName = {
    val checked = requireToken("Docker image", image)
    val parsed = Try {
      val name = DockerImageName.parse(checked)
      name.assertValid()
      name
    }.fold(
      ex => throw new IllegalArgumentException(s"Invalid Docker image name '$checked': ${ex.getMessage}", ex),
      identity
    )
    if (parsed.getUnversionedPart == compatibleWith) parsed
    else parsed.asCompatibleSubstituteFor(compatibleWith)
  }

  /** Ensures a container is running before reading its mapped port or connection URL. */
  def requireRunning(containerName: String, running: Boolean): Unit =
    if (!running)
      throw new IllegalStateException(
        s"$containerName is not running. Call start() (or use Using.resource / @Testcontainers) before reading its config."
      )
}
