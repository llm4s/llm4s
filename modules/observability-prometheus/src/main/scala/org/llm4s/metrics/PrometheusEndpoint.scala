// scalafix:off DisableSyntax.NoKeywordTry, DisableSyntax.NoKeywordCatch
package org.llm4s.metrics

import io.prometheus.metrics.model.registry.PrometheusRegistry
import io.prometheus.metrics.exporter.httpserver.HTTPServer
import org.llm4s.types.Result
import org.llm4s.error.ConfigurationError
import org.slf4j.LoggerFactory

/**
 * HTTP endpoint for exposing Prometheus metrics.
 *
 * Wraps the Prometheus HTTPServer and provides lifecycle management.
 * Use this to expose metrics at `/metrics` for Prometheus scraping.
 *
 * @example
 * {{{
 * val registry = new PrometheusRegistry()
 * val metrics = new PrometheusMetrics(registry)
 *
 * PrometheusEndpoint.start(9090, registry) match {
 *   case Right(endpoint) =>
 *     // Use `metrics` with LLM clients while Prometheus scrapes:
 *     // http://localhost:9090/metrics
 *     endpoint.stop()
 *   case Left(error) =>
 *     println(s"Failed to start Prometheus endpoint: \${error.message}")
 * }
 * }}}
 *
 * @param server Underlying HTTP server
 * @param host Host the server was bound to, or None for every interface
 * @param port Port the server is listening on
 */
final class PrometheusEndpoint private (
  private val server: HTTPServer,
  val host: Option[String],
  val port: Int
) {

  private val logger = LoggerFactory.getLogger(getClass)

  /**
   * Get the metrics endpoint URL.
   *
   * Prometheus should scrape this URL, for example
   * `http://localhost:9090/metrics` when the endpoint was started on port
   * 9090.
   */
  def url: String = {
    val shown = host.fold("localhost")(h => if (h.contains(":") && !h.startsWith("[")) s"[$h]" else h)
    s"http://$shown:$port/metrics"
  }

  /**
   * Stop the HTTP server.
   *
   * Safe to call multiple times.
   */
  def stop(): Unit =
    try {
      logger.info(s"Stopping Prometheus metrics endpoint on port $port")
      server.close()
    } catch {
      case e: Exception =>
        logger.warn(s"Error stopping Prometheus endpoint: ${e.getMessage}")
    }
}

object PrometheusEndpoint {

  private val logger = LoggerFactory.getLogger(getClass)

  /**
   * Start Prometheus HTTP endpoint.
   *
   * Creates an HTTP server that exposes the metrics from the given registry
   * at the `/metrics` endpoint on the specified port. Passing port `0` lets
   * the operating system choose an available port; the returned endpoint's
   * [[PrometheusEndpoint.url]] includes the actual bound port when available.
   *
   * @param port Port to listen on (default: 9090)
   * @param registry Prometheus collector registry containing metrics
   * @return Right(endpoint) on success, Left(error) if port unavailable or other failure
   */
  def start(port: Int, registry: PrometheusRegistry): Result[PrometheusEndpoint] =
    startServer(None, port, registry)

  /** Like `start(port, registry)`, but listens only on `host`. */
  def start(host: String, port: Int, registry: PrometheusRegistry): Result[PrometheusEndpoint] =
    startServer(Some(host), port, registry)

  private def startServer(
    host: Option[String],
    port: Int,
    registry: PrometheusRegistry
  ): Result[PrometheusEndpoint] =
    try {
      val builder = HTTPServer.builder().port(port).registry(registry)
      host.foreach(h => builder.hostname(h))
      val server     = builder.buildAndStart()
      val actualPort = if (port == 0) server.getPort else port
      val endpoint   = new PrometheusEndpoint(server, host, actualPort)
      logger.info(s"Prometheus metrics endpoint started: ${endpoint.url}")
      Right(endpoint)
    } catch {
      case _: java.net.BindException if host.isEmpty =>
        Left(
          ConfigurationError(
            s"Failed to start Prometheus endpoint on port $port: Port already in use. " +
              "Make sure no other service is using this port."
          )
        )
      case e: Exception =>
        val target = host.fold(s"port $port")(h => s"host $h, port $port")
        Left(ConfigurationError(s"Failed to start Prometheus endpoint on $target: ${e.getMessage}"))
    }
}
