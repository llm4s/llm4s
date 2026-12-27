package org.llm4s.agent.agui

import org.llm4s.annotation.Experimental
import org.llm4s.metrics.{ Metric, MetricsCollector }

import scala.concurrent.duration.*

/**
 * How a run is shown to an AG-UI client, and how [[AguiRun]] takes its input. Growth-prone: build it with
 * [[AguiOptions.default]] and the `with*` setters.
 *
 * @param raw send each durable event the mapping otherwise skips as a `RAW` event (`source: "llm4s"`)
 * @param exposeErrors send error messages as stored: in `RUN_ERROR` `llm4s:failed`, and in the `RAW` copies of
 *   `TaskFailed` and `RunFailed`. Off by default, because a stored error message can quote content; each then says
 *   `the run failed` (design, decision 7)
 * @param seedHistory seed a new thread from the input's earlier messages (`user`, `assistant`, `tool`). Off by
 *   default: an imported assistant or tool message is trusted as the client wrote it (design, settled point 3)
 * @param onIncomplete what input on a thread whose last run is incomplete does: [[AguiIncomplete.Refuse]] by default
 * @param strictInterrupts answer input with no `resume` on a suspended thread with `RUN_ERROR`
 *   `llm4s:resume_required`, as the AG-UI interrupts page's rule 4 says, instead of its pending interrupts again
 * @param outboundBytes the frames [[AguiRun]] holds for a slow client before the run's listener waits; at least 1
 * @param drainTimeout how long [[AguiRun]] waits, after the run ends, for a resubscription to deliver the run's last
 *   durable events, and for a cancelled run to end
 * @param maxResubscribes how many times [[AguiRun]] resubscribes after the client fell behind, or a relayed follow
 *                        after its subscription failed; at least 0
 * @param metrics where [[AguiRun]] counts its requests ([[AguiMetrics]]); none by default
 * @param stateView which part of the thread's state the client sees ([[AguiStateView]]); [[AguiStateView.none]] by
 *   default, which sends no state event but the `{}` snapshot of an interrupt ending (design, decision 5)
 * @param clientTools which of the tools a front end declares the model is offered ([[ClientToolPolicy]]);
 *   [[ClientToolPolicy.none]] by default, which ignores them
 * @param onUnanswered what a new message does on a thread that waits on client tools it brings no result for:
 *   [[AguiUnanswered.Decline]] by default
 */
@Experimental
final case class AguiOptions private (
  raw: Boolean,
  exposeErrors: Boolean,
  seedHistory: Boolean,
  onIncomplete: AguiIncomplete,
  strictInterrupts: Boolean,
  outboundBytes: Int,
  drainTimeout: FiniteDuration,
  maxResubscribes: Int,
  metrics: Option[MetricsCollector],
  stateView: AguiStateView,
  clientTools: ClientToolPolicy,
  onUnanswered: AguiUnanswered
):
  def withRaw(value: Boolean): AguiOptions                      = copy(raw = value)
  def withExposeErrors(value: Boolean): AguiOptions             = copy(exposeErrors = value)
  def withSeedHistory(value: Boolean): AguiOptions              = copy(seedHistory = value)
  def withOnIncomplete(value: AguiIncomplete): AguiOptions      = copy(onIncomplete = value)
  def withStrictInterrupts(value: Boolean): AguiOptions         = copy(strictInterrupts = value)
  def withOutboundBytes(value: Int): AguiOptions                = copy(outboundBytes = math.max(1, value))
  def withDrainTimeout(value: FiniteDuration): AguiOptions      = copy(drainTimeout = value)
  def withMaxResubscribes(value: Int): AguiOptions              = copy(maxResubscribes = math.max(0, value))
  def withMetrics(value: MetricsCollector): AguiOptions         = copy(metrics = Some(value))
  def withMetrics(value: Option[MetricsCollector]): AguiOptions = copy(metrics = value)
  def withStateView(value: AguiStateView): AguiOptions          = copy(stateView = value)
  def withClientTools(value: ClientToolPolicy): AguiOptions     = copy(clientTools = value)
  def withOnUnanswered(value: AguiUnanswered): AguiOptions      = copy(onUnanswered = value)

@Experimental
object AguiOptions:

  /** 4 MiB: the frames held for a slow client by default. */
  val DefaultOutboundBytes: Int = 4 * 1024 * 1024

  /**
   * No `RAW` events, error messages kept on the server, no seeding, incomplete runs refused, no state
   * shown, client tools ignored.
   */
  val default: AguiOptions = apply()

  def apply(
    raw: Boolean = false,
    exposeErrors: Boolean = false,
    seedHistory: Boolean = false,
    onIncomplete: AguiIncomplete = AguiIncomplete.Refuse,
    strictInterrupts: Boolean = false,
    outboundBytes: Int = DefaultOutboundBytes,
    drainTimeout: FiniteDuration = 5.seconds,
    maxResubscribes: Int = 3,
    metrics: Option[MetricsCollector] = None,
    stateView: AguiStateView = AguiStateView.none,
    clientTools: ClientToolPolicy = ClientToolPolicy.none,
    onUnanswered: AguiUnanswered = AguiUnanswered.Decline
  ): AguiOptions =
    new AguiOptions(
      raw,
      exposeErrors,
      seedHistory,
      onIncomplete,
      strictInterrupts,
      math.max(1, outboundBytes),
      drainTimeout,
      math.max(0, maxResubscribes),
      metrics,
      stateView,
      clientTools,
      onUnanswered
    )

/** What input on a thread whose last run is incomplete (cancelled, a client gone, timed out, crashed) does. */
@Experimental
enum AguiIncomplete:

  /** `RUN_ERROR` `llm4s:incomplete_run`: the application can still `recover` the thread. The default. */
  case Refuse

  /**
   * `Agent.abandon` closes the incomplete run, then the input's turn runs. A run stopped before its answer passed the
   * agent's `afterAgent` hooks (output guardrails, a review) is recovered first instead (`Agent.recover`), so the hooks
   * run again: abandoning would keep that answer as the turn's history. If that recovery fails, the input is refused
   * with `llm4s:incomplete_run`; if it suspends, its interrupts are sent.
   */
  case Abandon

/**
 * Whose run it is: the server names it, never the request body (design, decision 7). There is no default, so a
 * forgotten tenant is a compile error rather than a run in the shared space.
 */
@Experimental
enum AguiScope:

  /** A run of `tenantId`, acting for `principal`. */
  case Tenant(tenantId: org.llm4s.agent.graph.TenantId, principal: org.llm4s.agent.graph.Principal)

  /** A run with no tenant, for a server that has none. */
  case Unscoped

/**
 * What [[AguiRun]] counts with [[AguiOptions.metrics]] (design, decision 8). Each is labelled by the agent's id and
 * one bounded value; never a thread, run or interrupt id.
 */
@Experimental
object AguiMetrics:

  /** Requests by how they ended: `success`, `interrupt`, `cancelled`, `error`, or `client_gone` with no terminal. */
  val Runs: Metric.Counter =
    Metric.counter("llm4s.agui.runs", "AG-UI requests, by how they ended", "agent", "outcome")

  /** `RUN_ERROR`s by code, such as `llm4s:failed` or `llm4s:resume_incomplete`. */
  val Errors: Metric.Counter =
    Metric.counter("llm4s.agui.errors", "AG-UI requests that ended in RUN_ERROR, by code", "agent", "code")

  /**
   * Input llm4s ignored that a request sent: a field with a value (`state`, `context`, `forwardedProps`, and `tools`
   * with no client tools allowed), or, with them allowed, a `tool_message` for a call that is not the client's to answer.
   */
  val Ignored: Metric.Counter =
    Metric.counter("llm4s.agui.ignored", "RunAgentInput fields sent and ignored, by field", "agent", "field")

  /**
   * Client tools ([[AguiOptions.clientTools]]): requests whose tools were `offered` to the agent or `refused` (for
   * their tools, or for a message under [[AguiUnanswered.Refuse]]), and calls
   * `called` (sent to the client the first time), `answered` by it, and `declined` for want of an answer.
   */
  val ClientTools: Metric.Counter =
    Metric.counter("llm4s.agui.client.tools", "AG-UI client tools, by what became of them", "agent", "outcome")
