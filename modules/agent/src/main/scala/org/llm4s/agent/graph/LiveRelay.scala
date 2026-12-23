package org.llm4s.agent.graph

import org.llm4s.annotation.Experimental
import org.llm4s.metrics.MetricsCollector
import org.llm4s.types.Result

/**
 * Carries the live events of a run ([[StreamEvent.Live]]) to the other runtimes that share its store (RFC 0015, #3458),
 * so that a subscription on one instance sees the text, reasoning and tool calls of a run that executes on another. Give
 * the same relay, or one over the same transport, to each `GraphRuntime`. Live events are never stored, so a relay keeps
 * nothing: what a subscriber was not there for, or what a full queue dropped, it is told of as a [[StreamEvent.LiveGap]].
 *
 * The runtime does everything but the transport: it batches a run's live events into a [[RelayFrame]], places each
 * among the thread's durable events, and refuses a frame of a claim that lost the thread, of another tenant, sent twice
 * or too old. What it needs of an implementation (`LiveRelayContract` in `llm4s-agent-testkit` checks it):
 *
 *  - [[publish]] returns without waiting for the network, and never throws: a frame that cannot be queued or sent is
 *    dropped, and counted in [[metrics]];
 *  - a frame published is given to every live subscription of its route ([[RelayFrame.route]]) at most once, the
 *    publisher's own included;
 *  - frames of one publisher arrive in the order it published them. None is promised across publishers. A transport that
 *    cannot keep the order puts the frames back in order before it calls `onFrame`: one that comes after a later one is
 *    refused as a replay;
 *  - `onFrame` is never called once [[RelaySubscription.cancel]] has returned;
 *  - a failure loses live detail, never a durable event, a commit or a run.
 */
@Experimental
trait LiveRelay:
  /** The bounds every runtime that shares this relay applies alike. */
  def settings: RelaySettings

  /**
   * Where this relay, and the runtimes given it, count frames and events (`AgentMetrics`, `llm4s.relay.*`): nowhere by
   * default. No label is a thread, run or tenant id.
   */
  def metrics: MetricsCollector = MetricsCollector.noop

  /** Sends `frame`, or queues it to be sent. Never blocks and never throws. */
  def publish(frame: RelayFrame): Unit

  /**
   * Calls `onFrame` with each frame of `threadId` that arrives from now on, until cancelled. `onFrame` runs on the
   * relay's own thread, hands the frame off and returns at once. It may be given a frame of another thread whose route is
   * the same, which it drops.
   */
  def subscribe(threadId: ThreadId)(onFrame: RelayFrame => Unit): Result[RelaySubscription]

  /** Ends every subscription and releases what the relay holds. Frames published later are dropped. */
  def close(): Unit

@Experimental
object LiveRelay:
  /** Publishes nothing and delivers nothing: the default, with which a runtime relays no live event. */
  val none: LiveRelay = new LiveRelay:
    val settings: RelaySettings          = RelaySettings.default
    def publish(frame: RelayFrame): Unit = ()
    def subscribe(threadId: ThreadId)(onFrame: RelayFrame => Unit): Result[RelaySubscription] =
      Right(() => ())
    def close(): Unit = ()

/** A thread's frames as they arrive; see [[LiveRelay.subscribe]]. */
@Experimental
trait RelaySubscription:
  /** Once this returns no `onFrame` call is running and none will start. */
  def cancel(): Unit
