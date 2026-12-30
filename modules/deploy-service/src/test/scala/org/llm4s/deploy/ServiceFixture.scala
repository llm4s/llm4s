package org.llm4s.deploy

import org.llm4s.agent.Agent
import org.llm4s.agent.graph.{ GraphRuntime, InMemoryCheckpointer, LiveRelay }
import org.llm4s.agent.service.*

import scala.concurrent.duration.*

/** An example service over a fresh in-memory store, with a worker that polls fast. Shut it down with [[stop]]. */
final class ServiceFixture(
  toolDelay: FiniteDuration = 50.millis,
  startWorker: Boolean = true,
  eventsWait: FiniteDuration = 200.millis,
  webhooks: Option[WebhookEndpoints] = None,
  approval: Boolean = false,
  aguiKeepAlive: FiniteDuration = 15.seconds,
  a2aKeepAlive: FiniteDuration = 3.seconds,
  maxBodyBytes: Int = AgentServiceConfig.DefaultMaxBodyBytes,
  relay: LiveRelay = LiveRelay.none
) {

  val config: AgentServiceConfig =
    AgentServiceConfig.default.copy(
      toolDelay = toolDelay,
      eventsWait = eventsWait,
      pageSize = 3,
      approval = approval,
      aguiKeepAlive = aguiKeepAlive,
      a2aKeepAlive = a2aKeepAlive,
      maxBodyBytes = maxBodyBytes
    )

  val store: InMemoryCheckpointer = new InMemoryCheckpointer()

  private val queueSettings = RunQueueSettings(lease = LeasePolicy(ttl = 2.seconds, renewEvery = 200.millis))

  /**
   * The worker's agent, and the AG-UI route's (`agent`), which streams, over one runtime, as `ServiceRuntime` builds
   * them.
   */
  private val (queued, streaming) = ExampleAgent
    .queuedAndStreaming(
      config.agentId,
      new DemoModel(toolDelay),
      new GraphRuntime(store, relay = relay),
      config,
      relayed = relay ne LiveRelay.none
    )
    .fold(e => throw new IllegalStateException(e.message), identity)

  /** What the AG-UI route runs in this process. */
  val agent: Agent = streaming

  val worker: AgentWorker =
    AgentWorker(
      store.runQueue,
      store,
      Seq(QueuedAgent(queued)),
      WorkerSettings(
        pollInterval = 20.millis,
        sweepEvery = None,
        drainGrace = 2.seconds,
        retryDelay = 50.millis,
        maxRetryDelay = 200.millis
      ),
      queueSettings
    ).fold(e => throw new IllegalStateException(e.message), identity)

  val submitter: RunSubmitter = new RunSubmitter(store.runQueue, store, queueSettings, webhooks = webhooks)

  val service: AgentService = new AgentService(submitter, store, config.agentId, Some(worker))

  if (startWorker) worker.start()

  def stop(): Unit = worker.shutdown(): Unit
}
