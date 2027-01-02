package org.llm4s.spring

import org.llm4s.annotation.Experimental
import org.springframework.boot.autoconfigure.service.connection.ConnectionDetails

/**
 * Details required to connect llm4s's Ollama provider to a running Ollama server, supplied by Spring Boot's
 * `@ServiceConnection` support when an `OllamaContainer` bean is present in a test context.
 *
 * Lives in `llm4s-spring-boot-starter` with no runtime dependency on Testcontainers: only
 * [[OllamaContainerConnectionDetailsFactory]] (loaded via `META-INF/spring.factories` when `spring-boot-testcontainers`
 * is on the test classpath) touches `org.testcontainers`.
 *
 * Experimental: the shape may change after a release of feedback.
 */
@Experimental
trait OllamaConnectionDetails extends ConnectionDetails {

  /** Base HTTP URL of the Ollama server (for example `http://localhost:49152`). */
  def getBaseUrl(): String

  /** Model name pulled on the container, or `null` when the container does not expose one. */
  def getModel(): String = null
}

@Experimental
object OllamaConnectionDetails {

  /** Creates an [[OllamaConnectionDetails]] instance pointing at `baseUrl` with an optional pre-pulled `model`. */
  def apply(baseUrl: String, model: Option[String] = None): OllamaConnectionDetails =
    new OllamaConnectionDetails {
      override def getBaseUrl(): String = baseUrl
      override def getModel(): String   = model.orNull
    }
}
