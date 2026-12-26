package org.llm4s.spiffe

import io.grpc.StatusRuntimeException
import io.spiffe.spiffeid.SpiffeId
import io.spiffe.workloadapi.{ DefaultWorkloadApiClient, WorkloadApiClient }
import org.llm4s.annotation.Experimental
import org.llm4s.error.{ AuthenticationError, CancelledError, ConfigurationError }
import org.llm4s.security.Secret
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.llm4s.types.Result

import java.util.concurrent.{ ExecutionException, FutureTask, TimeUnit, TimeoutException }
import scala.annotation.tailrec
import scala.concurrent.duration.*
import scala.util.{ Failure, Success, Try, Using }

/** JWT-SVIDs from the SPIFFE Workload API. A bad setting is a `ConfigurationError`, a failed fetch an `AuthenticationError`. */
@Experimental
object SpiffeWorkloadApi:

  private val Operation = "SPIFFE JWT-SVID fetch"

  /** The deadline of one call to the agent. */
  val DefaultTimeout: FiniteDuration = 10.seconds

  private val Provider = ProviderId("workload-identity")

  /**
   * An optional startup check: waits up to `limit` for the agent to issue a SVID for `audience`. A failed fetch, as
   * from a socket that is not mounted yet, is tried again; a configuration error is returned at once. An interrupt
   * ends the wait with a `CancelledError` and leaves the thread's interrupt flag set.
   */
  def await(
    socket: Option[String],
    audience: String,
    limit: FiniteDuration,
    spiffeId: Option[String] = None,
    retryDelay: FiniteDuration = 500.millis
  ): Result[Unit] =
    val deadline = limit.fromNow

    @tailrec
    def attempt(): Result[Unit] =
      val timeout = deadline.timeLeft.max(1.milli).min(DefaultTimeout)
      fetch(socket, audience, spiffeId, timeout) match
        case Right(_)                                       => Right(())
        case Left(error: ConfigurationError)                => Left(error)
        case Left(error: CancelledError)                    => Left(error)
        case Left(error) if deadline.timeLeft <= retryDelay => Left(error)
        case Left(_) =>
          CancelledError.attempt(Operation)(Right(Thread.sleep(retryDelay.toMillis))) match
            case Left(error) => Left(error)
            case Right(_)    => attempt()

    attempt()

  private[spiffe] def fetch(
    socket: Option[String],
    audience: String,
    spiffeId: Option[String],
    timeout: FiniteDuration
  ): Result[Secret] =
    val where = socket.getOrElse("SPIFFE_ENDPOINT_SOCKET")
    for
      id <- spiffeId.fold[Result[Option[SpiffeId]]](Right(None))(parse)
      // Opened on the worker, so a call cancelled before the worker starts leaves no open client.
      token <- bounded(where, audience, timeout) {
        Try(open(socket)).toEither.left
          .map(e => ConfigurationError(s"SPIFFE Workload API socket $where is not usable: ${e.getClass.getSimpleName}"))
          .map(read(_, audience, id))
      }
    yield token

  private def parse(value: String): Result[Option[SpiffeId]] =
    Try(SpiffeId.parse(value)).toEither.left
      .map(_ => ConfigurationError(s"$value is not a valid SPIFFE ID"))
      .map(Some(_))

  private def open(socket: Option[String]): WorkloadApiClient =
    val options = DefaultWorkloadApiClient.ClientOptions.builder()
    socket.foreach(options.spiffeSocketPath)
    DefaultWorkloadApiClient.newClient(options.build())

  private def read(client: WorkloadApiClient, audience: String, spiffeId: Option[SpiffeId]): String =
    Using.resource(client) { api =>
      spiffeId.fold(api.fetchJwtSvid(audience))(id => api.fetchJwtSvid(id, audience)).getToken
    }

  /** Runs `fetch` on its own thread, so an agent that never answers cannot hang the caller. */
  private def bounded(where: String, audience: String, timeout: FiniteDuration)(
    fetch: => Result[String]
  ): Result[Secret] =
    def failure(reason: String) =
      Left(AuthenticationError(Provider, s"cannot fetch a JWT-SVID for audience $audience from $where: $reason"))

    val task   = new FutureTask[Result[String]](() => fetch)
    val worker = new Thread(task, "llm4s-spiffe-fetch")
    worker.setDaemon(true)
    worker.start()
    CancelledError.catchInterrupt(Try(task.get(timeout.toMillis, TimeUnit.MILLISECONDS))) match
      case Right(Success(result)) => result.map(Secret.unregistered)
      case Right(Failure(_: TimeoutException)) =>
        val _ = task.cancel(true)
        failure(s"no answer within $timeout")
      case Right(Failure(e: ExecutionException)) => failure(describe(e.getCause))
      case Right(Failure(e))                     => failure(e.getClass.getSimpleName)
      case Left(e) =>
        val _ = task.cancel(true)
        Thread.currentThread().interrupt()
        Left(CancelledError(Operation, Some(e)))

  /** Class name and gRPC status code only: an exception's message or status description may quote the token. */
  private def describe(cause: Throwable): String =
    val code = Iterator.iterate(cause)(_.getCause).takeWhile(Option(_).isDefined).collectFirst {
      case e: StatusRuntimeException => e.getStatus.getCode
    }
    cause.getClass.getSimpleName + code.fold("")(value => s" (gRPC $value)")
