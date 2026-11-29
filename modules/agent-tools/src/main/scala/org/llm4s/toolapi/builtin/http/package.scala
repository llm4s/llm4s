package org.llm4s.toolapi.builtin

/**
 * HTTP tools for making web requests.
 *
 * These tools provide safe HTTP access with configurable
 * domain restrictions and method limitations.
 *
 * == Configuration ==
 *
 * All HTTP tools accept [[HttpConfig]] for request configuration:
 *
 * - Domain allowlists and blocklists for security
 * - Allowed HTTP methods
 * - Response size limits
 * - Timeout configuration
 *
 * == Available Tools ==
 *
 * - [[HTTPTool]]: Make HTTP requests (GET and HEAD by default; other methods when `HttpConfig.allowedMethods` names them)
 *
 * @example
 * {{{
 * import scala.concurrent.duration._
 * import org.llm4s.toolapi.builtin.http._
 * import org.llm4s.toolapi.ToolRegistry
 *
 * // Read-only HTTP tool (GET/HEAD only)
 * for {
 *   readOnlyTool <- HTTPTool.createSafe(HttpConfig.readOnly())
 *   registry     <- ToolRegistry.of(Seq(readOnlyTool))
 * } yield registry
 *
 * // Restricted to specific domains
 * for {
 *   restrictedTool <- HTTPTool.createSafe(HttpConfig.restricted(Seq("api.example.com", "data.example.org")))
 *   registry       <- ToolRegistry.of(Seq(restrictedTool))
 * } yield registry
 *
 * // The default methods (GET and HEAD) and SSRF guard, with a longer timeout and a larger response cap
 * for {
 *   fullTool <- HTTPTool.createSafe(HttpConfig(timeout = 60.seconds, maxResponseSize = 50 * 1024 * 1024))
 *   registry <- ToolRegistry.of(Seq(fullTool))
 * } yield registry
 * }}}
 */
package object http {

  /**
   * All HTTP tools with default configuration, returning a Result for safe error handling.
   */
  val allToolsSafe: org.llm4s.types.Result[Seq[org.llm4s.toolapi.ToolFunction[_]]] =
    HTTPTool.toolSafe.map(Seq(_))

}
