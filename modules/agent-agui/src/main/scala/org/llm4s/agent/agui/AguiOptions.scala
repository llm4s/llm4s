package org.llm4s.agent.agui

import org.llm4s.annotation.Experimental

/**
 * How a run is shown to an AG-UI client. Growth-prone: build it with [[AguiOptions.default]] and the `with*` setters.
 * Later slices of #2451 add the state view, input and buffering options the design lists.
 *
 * @param raw send each durable event the mapping otherwise skips as a `RAW` event (`source: "llm4s"`)
 * @param exposeErrors send error messages as stored: in `RUN_ERROR` `llm4s:failed`, and in the `RAW` copies of
 *   `TaskFailed` and `RunFailed`. Off by default, because a stored error message can quote content; each then says
 *   `the run failed` (design, decision 7)
 */
@Experimental
final case class AguiOptions private (raw: Boolean, exposeErrors: Boolean):
  def withRaw(value: Boolean): AguiOptions          = copy(raw = value)
  def withExposeErrors(value: Boolean): AguiOptions = copy(exposeErrors = value)

@Experimental
object AguiOptions:

  /** No `RAW` events, and error messages kept on the server. */
  val default: AguiOptions = new AguiOptions(raw = false, exposeErrors = false)

  def apply(raw: Boolean = false, exposeErrors: Boolean = false): AguiOptions = new AguiOptions(raw, exposeErrors)
