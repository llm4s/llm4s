package org.llm4s.deploy

import io.prometheus.metrics.expositionformats.PrometheusTextFormatWriter
import io.prometheus.metrics.model.registry.PrometheusRegistry
import org.llm4s.agent.Agent
import org.llm4s.agent.graph.{ InMemoryLiveRelay, LiveRelay, RelaySettings }
import org.llm4s.agent.graph.postgres.{ PostgresCheckpointerBackend, PostgresLiveRelay, RelayProtection }
import org.llm4s.agent.graph.spi.CheckpointStore
import org.llm4s.agent.metrics.MeteredCheckpointer
import org.llm4s.agent.service.{
  AgentWorker,
  DrainReport,
  QueuedAgent,
  QueuedInput,
  RunScheduler,
  RunSubmitter,
  Schedule,
  ScheduleError,
  ScheduleTarget,
  WebhookDispatcher,
  WebhookEndpoints,
  WebhookOutbox,
  WebhookSettings
}
import org.llm4s.config.{
  CheckpointerConfigLoader,
  RunQueueConfigLoader,
  RuntimeConfigLoader,
  WebhookConfigLoader,
  WorkerConfigLoader
}
import org.llm4s.error.ConfigurationError
import org.llm4s.llmconnect.LLMClient
import org.llm4s.metrics.{ MetricsCollector, PrometheusMetrics }
import org.llm4s.types.Result
import org.slf4j.LoggerFactory

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import scala.util.Try

/**
 * The example service's store, agent, worker and metrics, opened from configuration alone (design 4.60):
 *
 *  - the store and its run queue from `llm4s.agent.checkpointer` (`CheckpointerConfigLoader.open()`): `memory` by
 *    default, `postgres` with `LLM4S_CHECKPOINTER=postgres` and `LLM4S_CHECKPOINTER_POSTGRES_URL` / `_USER` /
 *    `_PASSWORD`, so several instances share threads;
 *  - the runtime's claim and watch policies from `llm4s.agent.runtime` (`RuntimeConfigLoader`), whose claim label is
 *    `LLM4S_RUNTIME_LABEL` - the pod name, in the manifests;
 *  - the queue's settings from `llm4s.agent.queue` and the worker's from `llm4s.agent.worker`, whose label is
 *    `LLM4S_WORKER_LABEL`;
 *  - with metrics on, a Prometheus registry fed by a `MeteredCheckpointer` and the worker (design 4.59);
 *  - with a webhook endpoint configured (`llm4s.deploy-service.webhook`, #2447), a submitter that refuses any other
 *    name and a `WebhookDispatcher` over the store's outbox, whose settings are `llm4s.agent.webhooks`. Every instance
 *    runs one; the outbox's leases keep two from sending one delivery at once;
 *  - with a store that keeps schedules, a `RunScheduler` over them on every instance (#2446): instances contend only
 *    in the store's claim of each fire time, so each fires once. With `llm4s.deploy-service.schedule.cron` set, the
 *    configured schedule is created when the runtime is built, unless the store already has it.
 *
 * [[agent]] is the AG-UI and A2A routes' ([[AguiRoutes]], [[A2aRoutes]]): the worker's agent with streaming on, over
 * the same runtime, so a turn a route runs in this process shares the queue's threads. The worker's own agent streams only
 * with a relay (`llm4s.deploy-service.relay`), which carries what its runs send to the instance that follows them.
 *
 * [[start]] starts the worker, the dispatcher and the scheduler; [[drain]] stops the scheduler, then drains the worker
 * (`AgentWorker.shutdown`); [[close]] drains, stops the dispatcher, and closes the client, the relay and the store.
 */
final class ServiceRuntime private (
  val service: AgentService,
  val agent: Agent,
  val metrics: MetricsCollector,
  val worker: AgentWorker,
  val store: CheckpointStore,
  client: LLMClient,
  registry: Option[PrometheusRegistry],
  dispatcher: Option[WebhookDispatcher],
  val scheduler: Option[RunScheduler],
  relay: LiveRelay
):

  private val logger  = LoggerFactory.getLogger(getClass)
  private val drained = new AtomicBoolean(false)
  private val closed  = new AtomicBoolean(false)

  /** Renders the metrics in Prometheus text format; `None` with metrics off. */
  val metricsText: Option[() => String] = registry.map(r =>
    () =>
      val out = new ByteArrayOutputStream()
      PrometheusTextFormatWriter.create().write(out, r.scrape())
      out.toString(StandardCharsets.UTF_8)
  )

  /** Starts the worker taking queued runs, the webhook dispatcher when one is configured, and the scheduler. */
  def start(): Unit =
    worker.start()
    dispatcher.foreach(_.start())
    scheduler.foreach(_.start())

  /**
   * Stops the scheduler, so no firing is claimed while the worker drains, then drains the worker: it stops taking
   * entries, lets running runs finish within `llm4s.agent.worker.drain.grace`, then cancels the rest, whose entries
   * another instance recovers at once. Only the first call drains; later ones answer an empty report. The HTTP
   * endpoints keep answering from the store until [[close]].
   */
  def drain(): DrainReport =
    if !drained.compareAndSet(false, true) then DrainReport(Vector.empty, Vector.empty, Vector.empty)
    else
      // first, so no firing is claimed during the drain grace for a worker that is stopping; a firing it claimed and
      // had not settled is re-driven by another instance's scheduler
      scheduler.foreach(s => Try(s.shutdown()).failed.foreach(e => logger.warn("Stopping the scheduler failed", e)))
      val report = worker.shutdown()
      logger.info(
        s"Drained: ${report.finished.size} finished, ${report.cancelled.size} cancelled, " +
          s"${report.abandoned.size} abandoned"
      )
      report

  /**
   * [[drain]], then stops the webhook dispatcher - a delivery in flight past its attempt timeout keeps its lease, and
   * another instance sends it again once the lease expires - and closes the model client and the store, once.
   */
  def close(): Unit =
    drain(): Unit
    if closed.compareAndSet(false, true) then
      dispatcher.foreach(d =>
        Try(d.shutdown()).failed.foreach(e => logger.warn("Stopping the webhook dispatcher failed", e))
      )
      Try(client.close()).failed.foreach(e => logger.warn("Closing the model client failed", e))
      Try(relay.close()).failed.foreach(e => logger.warn("Closing the live relay failed", e))
      Try(store.close()).failed.foreach(e => logger.warn("Closing the checkpoint store failed", e))

object ServiceRuntime:

  private val logger = LoggerFactory.getLogger(classOf[ServiceRuntime])

  /** Opens the store `llm4s.agent.checkpointer` names and builds the service over it; nothing is left open on failure. */
  def open(config: AgentServiceConfig): Result[ServiceRuntime] =
    CheckpointerConfigLoader.open().flatMap { store =>
      val built = over(store, config)
      built.left.foreach(_ => store.close())
      built
    }

  /** The service over an open `store`, which the result's [[ServiceRuntime.close]] closes. */
  def over(store: CheckpointStore, config: AgentServiceConfig): Result[ServiceRuntime] =
    val registry = Option.when(config.metricsEnabled)(new PrometheusRegistry())
    val metrics  = registry.fold(MetricsCollector.noop)(new PrometheusMetrics(_))
    val checkpointer =
      if config.metricsEnabled then MeteredCheckpointer(store.checkpointer, metrics) else store.checkpointer
    for
      queue          <- store.runQueue
      queueSettings  <- RunQueueConfigLoader.load()
      workerSettings <- WorkerConfigLoader.load()
      relay          <- relayOf(store.kind, config.relay, metrics)
      runtime        <- RuntimeConfigLoader.runtime(checkpointer, relay)
      // read before anything opens: the dispatcher, which makes its own HTTP client, is built last
      hooks <- config.webhook.fold[Result[Option[(WebhookEndpoints, WebhookOutbox, WebhookSettings)]]](Right(None)) {
        (name, endpoint) =>
          for
            outbox   <- store.webhookOutbox
            settings <- WebhookConfigLoader.load()
          yield Some((WebhookEndpoints.of(Map(name -> endpoint)), outbox, settings))
      }
      schedules <- (store.scheduleStore, config.schedule) match
        case (Right(found), _) => Right(Some(found))
        case (Left(_), None)   => Right(None)
        // a configured schedule needs a store that keeps schedules
        case (Left(missing), Some(_)) => Left(missing)
      client <- ExampleAgent.client(config)
      built = for
        // the worker's agent, and the AG-UI and A2A routes': the same graph over the same runtime, streaming its model calls
        agents <- ExampleAgent.queuedAndStreaming(
          config.agentId,
          client,
          runtime,
          config,
          metrics,
          relayed = config.relay.isDefined
        )
        (queued, agent) = agents
        worker <- AgentWorker(queue, checkpointer, Seq(QueuedAgent(queued)), workerSettings, queueSettings, metrics)
      yield (agent, worker)
      _ = built.left.foreach(_ => Try(client.close()))
      started <- built
      submitter = new RunSubmitter(queue, checkpointer, queueSettings, metrics, hooks.map(_._1))
      scheduler = schedules.map(new RunScheduler(_, submitter, runtime, metrics = metrics))
      _ <- scheduler
        .zip(config.schedule)
        .fold[Result[Unit]](Right(()))(created(_, _, config))
        .left
        .map { e =>
          Try(client.close()); e
        }
    yield
      val dispatcher =
        hooks.map((endpoints, outbox, settings) => new WebhookDispatcher(outbox, endpoints, settings, metrics))
      val (agent, worker) = started
      new ServiceRuntime(
        new AgentService(submitter, checkpointer, config.agentId, Some(worker)),
        agent,
        metrics,
        worker,
        store,
        client,
        registry,
        dispatcher,
        scheduler,
        relay
      )

  /**
   * The relay between the instances that share the store: over a `postgres` store's own database; within the process for
   * `memory`, whose runtime is the only one there is; none for a store whose instances have no way to reach each other.
   * It opens no connection until it is used, so a start that fails later leaves nothing open.
   */
  private def relayOf(kind: String, protection: Option[RelayProtection], metrics: MetricsCollector): Result[LiveRelay] =
    (kind, protection) match
      case (_, None)           => Right(LiveRelay.none)
      case ("memory", Some(_)) => Right(new InMemoryLiveRelay(RelaySettings.default, metrics))
      case (PostgresCheckpointerBackend.Kind, Some(p)) =>
        CheckpointerConfigLoader.settings().flatMap(PostgresLiveRelay.open(_, p, metrics))
      case (other, Some(_)) =>
        val key = s"${AgentServiceConfig.Path}.relay.mode"
        Left(ConfigurationError(s"$key must be off with a '$other' store: only postgres has a relay", List(key)))

  /**
   * Creates the configured schedule unless the store has one of its id (design decision 1: a deployment creates its
   * schedules at start, taking `Exists` as success), naming the service's webhook when one is configured.
   */
  private def created(scheduler: RunScheduler, example: ExampleSchedule, config: AgentServiceConfig): Result[Unit] =
    val schedule = Schedule(
      example.id,
      config.agentId,
      example.cron,
      QueuedInput.query(example.query),
      target = ScheduleTarget.FreshThread(Some(example.keepFor)),
      zone = example.zone,
      webhook = config.webhook.map(_._1)
    )
    scheduler.create(schedule) match
      case Right(_)                      => Right(())
      case Left(_: ScheduleError.Exists) =>
        // the store's schedule wins: a changed cron in the configuration is not applied to it
        logger.info(s"Schedule '${example.id.value}' exists; kept as stored, not as configured")
        Right(())
      case Left(error) => Left(error)
