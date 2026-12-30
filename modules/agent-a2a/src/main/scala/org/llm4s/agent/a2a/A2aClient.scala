package org.llm4s.agent.a2a

import org.llm4s.annotation.Experimental
import org.llm4s.error.{ CancelledError, LLMError, NetworkError, TimeoutError, ValidationError }
import org.llm4s.http.Llm4sHttpClient
import org.llm4s.security.KnownSecrets
import org.llm4s.syntax.toResult
import org.llm4s.types.Result

import java.util.UUID
import java.util.concurrent.FutureTask
import scala.annotation.tailrec
import scala.concurrent.duration.{ Duration, DurationInt, DurationLong, FiniteDuration }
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
    deliver(message, new RemoteTask(onUpdate, agent.url))

  /**
   * Answers `question` and returns what comes of the task then: its answer, or the agent's next question.
   *
   * It asks for the task first, and sends `input` only when `question` is what the task waits for. So the same answer can
   * be given again, after a crash for instance: when the task went on meanwhile, this waits for its end as [[await]]
   * does, and when it waits on another question by now, that one is returned and `input` is not sent. That is a best
   * effort: two calls at the same moment can both send. The agent may drop the second by its `messageId`, but A2A does
   * not make it do so.
   *
   * Whoever gave the answer, it is sent with this client's credentials, so the application checks who may give it. A
   * client of another agent than the one that asked refuses it.
   *
   * @param messageId the message's id, the same each time the same answer is given; a new one when `None`.
   * @param onUpdate  hears what the agent does once `input` is sent, as in [[stream]].
   */
  def answer(
    question: A2aQuestion,
    input: A2aInput,
    messageId: Option[String] = None,
    onUpdate: A2aUpdate => Unit = _ => ()
  ): Result[A2aAnswer] =
    def message(part: ujson.Obj) =
      val json = ujson.Obj(
        "messageId" -> messageId.getOrElse(UUID.randomUUID().toString),
        "role"      -> "ROLE_USER",
        "parts"     -> ujson.Arr(part)
      )
      question.contextId.foreach(id => json("contextId") = id)
      json("taskId") = question.taskId
      json
    for
      _ <- mine(question.agent)
      _ <- Either.cond(messageId.forall(!_.isBlank), (), ValidationError("messageId", "must not be blank"))
      part <- input match
        case A2aInput.Text(value) if value.isBlank => Left(ValidationError("input", "must not be blank"))
        case A2aInput.Text(value)                  => Right(Wire.text(value))
        case A2aInput.Data(value)                  => Right(Wire.data(value))
      now <- poll(question.taskId)(task => !task.settled)
      reply <-
        if now.asks(question) then
          val task = new RemoteTask(onUpdate, agent.url, Some(question.taskId), Some(question))
          deliver(message(part), task).left.map(unavailable(question.taskId, _))
        else now.answer
    yield reply

  /**
   * Goes on with a task once somebody has signed in for it. Nothing is sent but `GetTask`: the agent learns of the
   * sign-in by itself. When it has not after [[A2aClientOptions.requestTimeout]], or needs another one, the result is
   * [[A2aError.SignInRequired]] again. Otherwise this is [[await]].
   */
  def signedIn(signIn: A2aSignIn): Result[A2aAnswer] =
    val patience = System.nanoTime() + options.requestTimeout.toNanos
    mine(signIn.agent)
      .flatMap(_ =>
        poll(signIn.taskId)(task => !task.settled || (task.waitsFor(signIn) && System.nanoTime() < patience))
      )
      .flatMap(_.answer)

  /**
   * Waits until the task `taskId` ends or waits for its caller, and returns what [[send]] would. It asks with `GetTask`,
   * in growing steps up to 5 seconds, for as long as [[A2aClientOptions.callTimeout]]. As in the other calls, an
   * interrupt of the thread cancels the remote task.
   */
  def await(taskId: String): Result[A2aAnswer] = poll(taskId)(task => !task.settled).flatMap(_.answer)

  /** Asks for the task until it no longer `waits`. */
  private def poll(taskId: String)(waits: RemoteTask => Boolean): Result[RemoteTask] =
    val end = System.nanoTime() + options.callTimeout.toNanos
    @tailrec def next(step: FiniteDuration): Result[RemoteTask] =
      val task = new RemoteTask(_ => (), agent.url, Some(taskId))
      short("GetTask", taskId, task) match
        case Left(error)              => Left(unavailable(taskId, error))
        case Right(_) if !waits(task) => Right(task)
        case Right(_) =>
          val left = (end - System.nanoTime()).nanos
          if left <= Duration.Zero then
            val limit = options.callTimeout
            Left(task.lost(Some(TimeoutError(s"The remote task took longer than $limit", limit, "a2a.await"))))
          else
            CancelledError.attempt("a2a.await")(Right(Thread.sleep(step.min(left).toMillis.max(1)))) match
              case Left(interrupted) => Left(interrupted)
              case Right(_)          => next((step * 2).min(A2aClient.LongestStep))
    next(A2aClient.FirstStep).left.map { error =>
      if error.isInstanceOf[CancelledError] then cancel(taskId): Unit
      error
    }

  private def mine(asker: String): Result[Unit] =
    Either.cond(
      asker == agent.url,
      (),
      ValidationError("agent", "another agent asked for this than the one this client calls")
    )

  private def unavailable(taskId: String, error: LLMError): LLMError = error match
    case A2aError.Refused(A2aClient.TaskNotFound, _) => A2aError.TaskUnavailable(taskId)
    case other                                       => other

  /** Sends `message`, and follows the reply in `task` to its answer. */
  private def deliver(message: ujson.Obj, task: RemoteTask): Result[A2aAnswer] =
    val (method, head) =
      if agent.streaming then ("SendStreamingMessage", options.idleTimeout) else ("SendMessage", options.callTimeout)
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
      // the agent did not take the message, so there is no answer that was lost
      case Left(refused: A2aError.Refused) if task.state.isEmpty => Left(refused)
      case _ => Left(task.lost(read.left.toOption.orElse(ended.left.toOption)))

  /**
   * Cancels the remote task `taskId` and returns the state it is in then, which may be another than `Canceled` when it
   * ended first. It works from an interrupted thread, whose interrupt flag it keeps: it does not stop waiting for an
   * interrupt, but for no longer than the short [[A2aClientOptions.requestTimeout]] allows.
   */
  def cancel(taskId: String): Result[A2aTaskState] =
    val task = new RemoteTask(_ => (), agent.url)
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

  /** The JSON-RPC code of A2A's `TaskNotFoundError`. */
  private val TaskNotFound = -32001

  // how long [[A2aClient.await]] waits before it asks again, at first and at most
  private val FirstStep   = 250.millis
  private val LongestStep = 5.seconds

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
