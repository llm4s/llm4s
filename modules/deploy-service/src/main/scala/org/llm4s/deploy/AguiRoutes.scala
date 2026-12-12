package org.llm4s.deploy

import org.llm4s.agent.Agent
import org.llm4s.agent.agui.{
  AguiEvent,
  AguiIncomplete,
  AguiInput,
  AguiMapper,
  AguiOptions,
  AguiRun,
  AguiScope,
  AguiSse
}
import org.llm4s.agent.graph.{ Principal, TenantId }
import org.llm4s.error.{ CancelledError, ValidationError }
import org.llm4s.metrics.MetricsCollector

import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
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
 *    without one gets them again. `400` for a body that is not a `RunAgentInput`; what the run refuses is a `RUN_ERROR`.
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
    AguiOptions.default.withOnIncomplete(AguiIncomplete.Abandon).withMetrics(metrics)

  @cask.post("/agui/threads/:threadId")
  def run(threadId: String, request: cask.Request): cask.Response[geny.Writable] = {
    val scope = scopeOf(AgentRoutes.tenantOf(request))
    inputOf(threadId, request.text()) match {
      case Left(error) => refused(service.errorReply(error))
      case Right(input) =>
        stream(config.aguiKeepAlive)(emit => AguiRun.stream(agent, input, scope, options)(emit))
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
            case Left(_) =>
              val run = entry.id.value.toString
              emit(AguiEvent.RunStarted(entry.threadId.value, run, None))
              emit(AguiEvent.RunError(AguiMapper.FailedMessage, Some(AguiMapper.Codes.Failed)))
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

      val beat = Thread.ofVirtual().name("agui-keep-alive").start { () =>
        var alive = true
        while alive do
          alive =
            // an interrupt is the request's end (close, below): the loop ends quietly. `Try` would not catch it
            CancelledError.catchInterrupt(TimeUnit.NANOSECONDS.sleep(keepAlive.toNanos)).isRight &&
              Try(write(AgentRoutes.KeepAlive)).fold(
                _ => {
                  locked(flag)(if open then caller.interrupt())
                  false
                },
                _ => true
              )
      }
      Using.resource(new AutoCloseable {
        def close(): Unit = {
          locked(flag) { open = false }
          beat.interrupt()
          // the interrupt was this stream's signal, or `AguiRun` setting it again: not the server's to see. Cleared
          // before the join, which would otherwise throw, and after it
          Thread.interrupted(): Unit
          while beat.isAlive do CancelledError.catchInterrupt(beat.join()): Unit
          Thread.interrupted(): Unit
        }
      })(_ => body(event => write(AguiSse.frame(event))))
    }
  }
}
