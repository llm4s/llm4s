package org.llm4s.deploy

import org.llm4s.agent.Agent
import org.llm4s.agent.agui.{
  AguiMetrics,
  AguiEvent,
  AguiIncomplete,
  AguiInput,
  AguiMapper,
  AguiOptions,
  AguiRun,
  AguiScope,
  AguiSse,
  ClientToolPolicy
}
import org.llm4s.agent.graph.{ Principal, TenantId }
import org.llm4s.agent.service.QueueEntry
import org.llm4s.error.{ CancelledError, ValidationError }
import org.llm4s.metrics.MetricsCollector

import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.locks.ReentrantLock
import scala.concurrent.duration.FiniteDuration
import scala.util.{ Try, Using }

/**
 * The example service's AG-UI endpoints (#2451; design `docs/superpowers/specs/2026-12-01-agui-protocol-design.md`,
 * slice U4), for a front end that speaks AG-UI (CopilotKit, any `@ag-ui/client` `HttpAgent`):
 *
 *  - `POST /agui/threads/{threadId}`: a `RunAgentInput` whose `threadId` is the path's. The turn runs in this process
 *    (`AguiRun.stream`) and its events come back as Server-Sent Events, text as it streams, ending with exactly one
 *    `RUN_FINISHED` or `RUN_ERROR`. A thread whose last run was cut off (its client left) is abandoned and the new
 *    turn runs (`AguiIncomplete.Abandon`); a suspended thread's interrupts are answered with `resume`, and input
 *    without one gets them again. `400` for a body that is not a `RunAgentInput`, `413` for one longer than
 *    `config.maxBodyBytes`, which is not parsed; what the run refuses is a `RUN_ERROR`. Tools the input declares
 *    (`tools`, a CopilotKit action) are offered to the model, under `ClientToolPolicy.strict`: a call ends the run for
 *    the front end to run the tool, and its next input brings the result (RFC 0017). This example takes any name; a real
 *    server lists the ones its own pages ship (`ClientToolPolicy.withAllow`).
 *  - `GET /agui/runs/{entryId}`: a run queued through `POST /threads/{threadId}/runs`, followed wherever a worker runs
 *    it (`AguiRun.follow`): no text events, which are never stored, then the closing `MESSAGES_SNAPSHOT` and terminal
 *    event. As for `GET /runs/{entryId}`: `404` for an id never issued, `410` for an entry reclaimed or
 *    another tenant's (`RunQueue.entry`).
 *
 * `X-Tenant-Id` names the tenant, as for [[AgentRoutes]]; nothing in the body picks the tenant, the principal or the
 * llm4s run. That header is not authentication, and this example does not check which user within a tenant owns a
 * thread: a real server must, before it calls `AguiRun`.
 *
 * Every response sends an SSE comment every `config.aguiKeepAlive`. A write that fails means the client left: the
 * request's thread is interrupted, which cancels an in-process run (and frees its thread) even while a tool call runs
 * and no event is due, and stops following a queued one, which goes on. The server needs a write timeout, so that a
 * client that stops reading does not hold a write (`DeployServiceMain` sets one).
 */
class AguiRoutes(agent: Agent, service: AgentService, config: AgentServiceConfig, metrics: MetricsCollector)
    extends cask.Routes {

  import AguiRoutes.*

  private val options =
    AguiOptions.default
      .withOnIncomplete(AguiIncomplete.Abandon)
      .withClientTools(ClientToolPolicy.strict)
      .withMetrics(metrics)

  @cask.post("/agui/threads/:threadId")
  def run(threadId: String, request: cask.Request): cask.Response[geny.Writable] = {
    val scope = scopeOf(AgentRoutes.tenantOf(request))
    AgentRoutes.bodyOf(request, config.maxBodyBytes) match {
      case None => refused(AgentRoutes.tooLarge(config.maxBodyBytes))
      case Some(body) =>
        inputOf(threadId, body) match {
          case Left(error) => refused(service.errorReply(error))
          case Right(input) =>
            stream(config.aguiKeepAlive)(emit => AguiRun.stream(agent, input, scope, options)(emit))
        }
    }
  }

  @cask.get("/agui/runs/:entryId")
  def follow(entryId: String, request: cask.Request): cask.Response[geny.Writable] = {
    val tenant = AgentRoutes.tenantOf(request)
    val opened = for {
      id    <- AgentService.entryIdOf(entryId)
      entry <- service.submitter.entry(tenant, id)
    } yield entry
    opened match {
      case Left(error) => refused(service.errorReply(error))
      case Right(entry) =>
        stream(config.aguiKeepAlive) { emit =>
          AguiRun.follow(
            agent,
            service.submitter,
            entry.id,
            scopeOf(tenant),
            options,
            config.pageSize,
            config.eventsWait
          )(
            emit
          ) match {
            case Right(_) => ()
            // the entry was reclaimed (or the store failed) since the read above, and nothing was written: the
            // stream still opens and closes, so the client sees one terminal event
            case Left(_) => unreadable(agent.id.value, metrics, entry, emit)
          }
        }
    }
  }

  initialize()
}

object AguiRoutes {

  /**
   * Who an AG-UI run acts for. The example has no authentication, so every run names this one principal; a real
   * server names the caller it authenticated.
   */
  val ExamplePrincipal: Principal = Principal("agui-example")

  private val SseHeaders =
    Seq("Content-Type" -> AguiSse.ContentType, "Cache-Control" -> "no-cache", "X-Accel-Buffering" -> "no")

  private[deploy] def scopeOf(tenant: Option[TenantId]): AguiScope =
    tenant.fold[AguiScope](AguiScope.Unscoped)(AguiScope.Tenant(_, ExamplePrincipal))

  /** The body as a `RunAgentInput` for the path's thread: a `ValidationError` (a `400`) otherwise. */
  private[deploy] def inputOf(threadId: String, body: String): Either[ValidationError, AguiInput] =
    for {
      _ <- AgentService.threadIdOf(threadId).left.map(e => ValidationError("threadId", e.message))
      input <- AguiInput.parse(body).left.map {
        case v: ValidationError => v
        case other              => ValidationError("input", other.message)
      }
      _ <- Either.cond(
        input.threadId.value == threadId,
        (),
        ValidationError("threadId", "the body's threadId must be the path's")
      )
    } yield input

  /**
   * `RUN_STARTED` then `RUN_ERROR` `llm4s:failed` for an entry the follow could no longer read, counted as `AguiRun`
   * counts a request (`llm4s.agui.runs` `error`, `llm4s.agui.errors`), or `client_gone` when a write fails: a client
   * that left is not an error, and its `IOException` stays here.
   */
  private[deploy] def unreadable(
    agentId: String,
    metrics: MetricsCollector,
    entry: QueueEntry,
    emit: AguiEvent => Unit
  ): Unit = {
    val events = Vector(
      AguiEvent.RunStarted(entry.threadId.value, entry.id.value.toString, None),
      AguiEvent.RunError(AguiMapper.FailedMessage, Some(AguiMapper.Codes.Failed))
    )
    // forall stops at the first write that fails
    if events.forall(e => Try(emit(e)).isSuccess) then {
      metrics.increment(AguiMetrics.Runs, Seq(agentId, "error"))
      metrics.increment(AguiMetrics.Errors, Seq(agentId, AguiMapper.Codes.Failed))
    } else metrics.increment(AguiMetrics.Runs, Seq(agentId, "client_gone"))
  }

  private def refused(reply: Reply): cask.Response[geny.Writable] =
    cask.Response(
      geny.Writable.StringWritable(ujson.write(reply.body)),
      reply.status,
      Seq("Content-Type" -> "application/json")
    )

  private def stream(keepAlive: FiniteDuration)(body: (AguiEvent => Unit) => Unit): cask.Response[geny.Writable] =
    cask.Response(new AguiStream(keepAlive, body), 200, SseHeaders)

  /**
   * An AG-UI response body: `body` runs on the request's thread and is given an `emit` that writes each event as an SSE
   * frame. Beside it, a keep-alive comment is written every `keepAlive`; the first that fails interrupts the request's
   * thread, so `AguiRun` learns the client left even when no event is due. Writes are one at a time.
   */
  final private[deploy] class AguiStream(keepAlive: FiniteDuration, body: (AguiEvent => Unit) => Unit)
      extends geny.Writable {

    override def httpContentType: Option[String] = Some(AguiSse.ContentType)

    override def writeBytesTo(out: OutputStream): Unit = {
      // locks, not monitors: the writers are virtual threads, which a blocking write inside `synchronized` would pin
      // to their carrier on JDK 21
      val writes = new ReentrantLock()
      val flag   = new ReentrantLock()
      val wake   = flag.newCondition()
      var open   = true // guarded by flag: while true the keep-alive may interrupt the request's thread
      val caller = Thread.currentThread()

      def locked[A](lock: ReentrantLock)(f: => A): A = {
        lock.lock()
        Using.resource(new AutoCloseable { def close(): Unit = lock.unlock() })(_ => f)
      }

      def write(text: String): Unit = locked(writes) {
        out.write(text.getBytes(StandardCharsets.UTF_8))
        out.flush()
      }

      // whether the stream is still open after one keep-alive interval: close (below) wakes it early. The keep-alive is
      // never interrupted, since an interrupt during its write would close the connection's channel
      def waited(): Boolean = locked(flag) {
        var left = keepAlive.toNanos
        while open && left > 0 do left = CancelledError.catchInterrupt(wake.awaitNanos(left)).getOrElse(0L)
        open
      }

      val beat = Thread.ofVirtual().name("agui-keep-alive").start { () =>
        var alive = true
        while alive do
          alive = waited() && Try(write(AgentRoutes.KeepAlive)).fold(
            _ => {
              // the client left: the request's thread is interrupted, so `AguiRun` cancels the run
              locked(flag)(if open then caller.interrupt())
              false
            },
            _ => true
          )
      }
      Using.resource(new AutoCloseable {
        def close(): Unit = {
          locked(flag) {
            open = false
            wake.signalAll()
          }
          // an interrupt of this thread was the keep-alive's signal, or `AguiRun` setting it again: not the server's to
          // see. Cleared before the join, which would otherwise throw, and after it
          Thread.interrupted(): Unit
          while beat.isAlive do CancelledError.catchInterrupt(beat.join()): Unit
          Thread.interrupted(): Unit
        }
      })(_ => body(event => write(AguiSse.frame(event))))
    }
  }
}
