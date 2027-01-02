package org.llm4s.caliban

import org.llm4s.annotation.Experimental

import scala.concurrent.duration.{ DurationInt, FiniteDuration }

/**
 * Limits and safety switches for tools built by [[CalibanTools]].
 *
 * By default mutations are disabled (`allowMutations = false`), so both field tools and the `graphql_query` tool are
 * read-only until the caller explicitly opts in with [[withAllowMutations]].
 *
 * @param allowMutations    when `true`, allows mutation field tools and mutation operations in `graphql_query`
 * @param maxDepth          maximum allowed query selection depth (must be positive)
 * @param maxCost           maximum allowed estimated query cost, using Caliban's `@cost` directive heuristic where
 *                          each unannotated field costs `1.0` (must be positive and finite)
 * @param maxSelectionDepth maximum nesting depth when auto-deriving a field tool's selection set (must be positive)
 * @param maxOutputChars    maximum number of characters allowed in successful results and error messages (must be positive)
 * @param timeout           execution timeout applied to each GraphQL request (must be positive)
 */
@Experimental
final case class CalibanOptions private (
  allowMutations: Boolean,
  maxDepth: Int,
  maxCost: Double,
  maxSelectionDepth: Int,
  maxOutputChars: Int,
  timeout: FiniteDuration
) {

  /** Enables or disables mutations for field tools and `graphql_query`. */
  def withAllowMutations(allowMutations: Boolean): CalibanOptions = copy(allowMutations = allowMutations)

  /** Sets the maximum allowed GraphQL query depth. */
  def withMaxDepth(maxDepth: Int): CalibanOptions = copy(maxDepth = maxDepth)

  /** Sets the maximum allowed estimated GraphQL query cost. */
  def withMaxCost(maxCost: Double): CalibanOptions = copy(maxCost = maxCost)

  /** Sets the maximum nesting depth for auto-derived field tool selection sets. */
  def withMaxSelectionDepth(maxSelectionDepth: Int): CalibanOptions = copy(maxSelectionDepth = maxSelectionDepth)

  /** Sets the maximum number of characters allowed in successful results and tool error messages. */
  def withMaxOutputChars(maxOutputChars: Int): CalibanOptions = copy(maxOutputChars = maxOutputChars)

  /** Sets the execution timeout for each GraphQL call. */
  def withTimeout(timeout: FiniteDuration): CalibanOptions = copy(timeout = timeout)

  private[caliban] def validate: List[String] =
    List(
      Option.when(maxDepth <= 0)(s"maxDepth must be positive, got $maxDepth"),
      Option.when(maxCost.isNaN || maxCost.isInfinite || maxCost <= 0.0)(
        s"maxCost must be a positive finite number, got $maxCost"
      ),
      Option.when(maxSelectionDepth <= 0)(s"maxSelectionDepth must be positive, got $maxSelectionDepth"),
      Option.when(maxOutputChars <= 0)(s"maxOutputChars must be positive, got $maxOutputChars"),
      Option.when(timeout.length <= 0)(s"timeout must be positive, got $timeout")
    ).flatten
}

/** Default [[CalibanOptions]] values and factory. */
@Experimental
object CalibanOptions {

  /** Default read-only options: no mutations, max depth 8, max cost 100, selection depth 3, timeout 30 seconds. */
  val default: CalibanOptions = new CalibanOptions(
    allowMutations = false,
    maxDepth = 8,
    maxCost = 100.0,
    maxSelectionDepth = 3,
    maxOutputChars = 2000,
    timeout = 30.seconds
  )

  /** Creates a [[CalibanOptions]] instance with defaults matching [[default]]. */
  def apply(
    allowMutations: Boolean = false,
    maxDepth: Int = 8,
    maxCost: Double = 100.0,
    maxSelectionDepth: Int = 3,
    maxOutputChars: Int = 2000,
    timeout: FiniteDuration = 30.seconds
  ): CalibanOptions =
    new CalibanOptions(allowMutations, maxDepth, maxCost, maxSelectionDepth, maxOutputChars, timeout)
}
