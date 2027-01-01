package org.llm4s.agent.a2a

import org.llm4s.annotation.Experimental
import org.llm4s.error.{ CancelledError, LLMError, NetworkError, TimeoutError }
import org.llm4s.http.Llm4sHttpClient
import org.llm4s.security.KnownSecrets
import org.llm4s.syntax.toResult
import org.llm4s.types.Result

import java.util.UUID
import java.util.concurrent.FutureTask
import scala.annotation.tailrec
import scala.util.Try

/**
 * A client of one remote A2A 1.0 agent over the JSON-RPC binding, made with [[A2aClient.connect]].
 *
 * Each message starts a task of its own, so several threads may call at once. A call blocks until the remote task ends
 * or asks for input. To give up on it, interrupt the thread: the client sends `CancelTask` when it knows the task, and
 * returns `CancelledError`.
 *
 * A stream that breaks off, or is silent for too long, is not an answer: the client asks for the task once, and returns
 * its answer if it has one by then and [[A2aError.NoAnswer]] otherwise.
 *
 * It writes no log, and it does not close `http`, which stays the application's.
 *
 * @param agent the remote agent, as its card describes it.
 */
@Experimental
final class A2aClient private (val agent: A2aRemoteAgent, rpc: RpcConnection, options: A2aClientOptions):
  import RpcConnection.Limits

  /** [[stream]], for the answer alone. */
  def send(text: String, contextId: Option[String] = None): Result[A2aAnswer] = stream(text, contextId)(_ => ())

  /**
   * Sends `text` to the agent, in the conversation `contextId` or a new one, and returns the answer. `onUpdate` hears
   * what the agent does meanwhile, on the calling thread. What it throws ends the call and is thrown on; the remote
   * task may then still be running.
   *
   * An agent whose card offers no streaming is sent `SendMessage`, which answers when the task has ended: `onUpdate`
   * then hears nothing before that, and giving up can only drop the connection, since the task's id is not known yet.
   */
  def stream(text: String, contextId: Option[String] = None)(onUpdate: A2aUpdate => Unit): Result[A2aAnswer] =
    deliver(UUID.randomUUID().toString, text, contextId)(onUpdate)

  /** [[stream]] with the message's id, for a caller that may send the same message again and has to say so. */
  private[a2a] def deliver(messageId: String, text: String, contextId: Option[String] = None)(
    onUpdate: A2aUpdate => Unit
  ): Result[A2aAnswer] =
    val message = ujson.Obj(
      "messageId" -> messageId,
      "role"      -> "ROLE_USER",
      "parts"     -> ujson.Arr(Wire.text(text))
    )
    contextId.foreach(id => message("contextId") = id)
    val (method, head) =
      if agent.streaming then ("SendStreamingMessage", options.idleTimeout) else ("SendMessage", options.callTimeout)
    val task   = new RemoteTask(onUpdate)
    val limits = Limits(head, options.idleTimeout, options.callTimeout, options.maxResponseBytes)
    val read =
      rpc.call(agent.url, method, ujson.Obj("message" -> message), limits)(task.receive(_).map(_ => !task.settled))
    // a reply that broke off: ask once for the task
    val ended = task.id match
      case Some(id) if !task.settled && read.left.forall(A2aClient.connectionLost) => short("GetTask", id, task)
      case _                                                                       => read
    ended match
      case Right(_) if task.settled => task.answer
      case Left(error: CancelledError) =>
        task.id.foreach(cancel)
        Left(error)
      case _ => Left(task.lost(read.left.toOption.orElse(ended.left.toOption)))

  /**
   * Cancels the remote task `taskId` and returns the state it is in then, which may be another than `Canceled` when it
   * ended first. It works from an interrupted thread, whose interrupt flag it keeps: it does not stop waiting for an
   * interrupt, but for no longer than the short [[A2aClientOptions.requestTimeout]] allows.
   */
  def cancel(taskId: String): Result[A2aTaskState] =
    val task = new RemoteTask(_ => ())
    // core's client sends nothing from an interrupted thread, so the request has a thread of its own
    val request = new FutureTask(() => Try(short("CancelTask", taskId, task)).toResult.flatten)
    Thread.ofVirtual().name("a2a-cancel").start(request)
    @tailrec def await(interrupted: Boolean): Result[Unit] = CancelledError.catchInterrupt(request.get()) match
      case Left(_) => await(interrupted = true)
      case Right(done) =>
        if interrupted then Thread.currentThread().interrupt()
        done
    await(interrupted = false).flatMap(_ => task.state.toRight(task.lost(None)))

  /** A request about a task that the agent answers at once, with the task. */
  private def short(method: String, taskId: String, task: RemoteTask): Result[Unit] =
    val limits =
      Limits(options.requestTimeout, options.requestTimeout, options.requestTimeout, options.maxResponseBytes)
    rpc.call(agent.url, method, ujson.Obj("id" -> taskId), limits)(task.whole(_).map(_ => false))

@Experimental
object A2aClient:

  /**
   * Fetches the card of the agent at `url`, from [[A2aAgentCard.WellKnownPath]] under it, and checks it: the agent must
   * speak A2A 1.0 over JSON-RPC, at an https endpoint on the card's own origin or one of
   * [[A2aClientOptions.allowedOrigins]]. A card is another party's text, and the application's credentials go where it
   * points. Nothing is sent when `url` itself is not https or a loopback address, unless the options allow it.
   *
   * @param http sends the requests. Redirects would take the credentials past these checks, so it must not follow them:
   *             the client of `Llm4sHttpClient.create` does not.
   */
  def connect(
    url: String,
    http: Llm4sHttpClient,
    options: A2aClientOptions = A2aClientOptions.default
  ): Result[A2aClient] =
    for
      valid <- options.validated
      card  <- RemoteCard.location(url, valid)
      // from here on an error that quotes one of them is masked
      _    = KnownSecrets.registerHeaders(valid.headers)
      rpc  = new RpcConnection(http, valid.headers)
      time = valid.requestTimeout
      json  <- rpc.get(card._1, RpcConnection.Limits(time, time, time, valid.maxCardBytes))
      agent <- RemoteCard.read(json, card._2, valid)
    yield new A2aClient(agent, rpc, valid)

  /** Whether the reply was lost on the way, so that the task itself may have gone on. */
  private def connectionLost(error: LLMError): Boolean = error match
    case _: NetworkError | _: TimeoutError => true
    case _                                 => false
