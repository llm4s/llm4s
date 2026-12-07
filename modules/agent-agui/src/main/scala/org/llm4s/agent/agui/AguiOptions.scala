package org.llm4s.agent.agui

import org.llm4s.annotation.Experimental

import scala.concurrent.duration.*

/**
 * How a run is shown to an AG-UI client, and how [[AguiRun]] takes its input. Growth-prone: build it with
 * [[AguiOptions.default]] and the `with*` setters. Slice U3 of #2451 adds the state view.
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
 * @param maxResubscribes how many times [[AguiRun]] resubscribes after the client fell behind; at least 0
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
  maxResubscribes: Int
):
  def withRaw(value: Boolean): AguiOptions                 = copy(raw = value)
  def withExposeErrors(value: Boolean): AguiOptions        = copy(exposeErrors = value)
  def withSeedHistory(value: Boolean): AguiOptions         = copy(seedHistory = value)
  def withOnIncomplete(value: AguiIncomplete): AguiOptions = copy(onIncomplete = value)
  def withStrictInterrupts(value: Boolean): AguiOptions    = copy(strictInterrupts = value)
  def withOutboundBytes(value: Int): AguiOptions           = copy(outboundBytes = math.max(1, value))
  def withDrainTimeout(value: FiniteDuration): AguiOptions = copy(drainTimeout = value)
  def withMaxResubscribes(value: Int): AguiOptions         = copy(maxResubscribes = math.max(0, value))

@Experimental
object AguiOptions:

  /** 4 MiB: the frames held for a slow client by default. */
  val DefaultOutboundBytes: Int = 4 * 1024 * 1024

  /** No `RAW` events, error messages kept on the server, no seeding, incomplete runs refused. */
  val default: AguiOptions = apply()

  def apply(
    raw: Boolean = false,
    exposeErrors: Boolean = false,
    seedHistory: Boolean = false,
    onIncomplete: AguiIncomplete = AguiIncomplete.Refuse,
    strictInterrupts: Boolean = false,
    outboundBytes: Int = DefaultOutboundBytes,
    drainTimeout: FiniteDuration = 5.seconds,
    maxResubscribes: Int = 3
  ): AguiOptions =
    new AguiOptions(
      raw,
      exposeErrors,
      seedHistory,
      onIncomplete,
      strictInterrupts,
      math.max(1, outboundBytes),
      drainTimeout,
      math.max(0, maxResubscribes)
    )

/** What input on a thread whose last run is incomplete (cancelled, a client gone, timed out, crashed) does. */
@Experimental
enum AguiIncomplete:

  /** `RUN_ERROR` `llm4s:incomplete_run`: the application can still `recover` the thread. The default. */
  case Refuse

  /** `Agent.abandon` closes the incomplete run, then the input's turn runs. */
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
