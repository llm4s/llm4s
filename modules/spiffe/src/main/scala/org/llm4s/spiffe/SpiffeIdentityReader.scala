package org.llm4s.spiffe

import io.spiffe.workloadapi.DefaultWorkloadApiClient
import org.llm4s.error.AuthenticationError
import org.llm4s.llmconnect.auth.{ IdentityTokenProvider, SocketIdentityReader }
import org.llm4s.security.Secret
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.llm4s.types.Result

import java.util.concurrent.{ ExecutionException, FutureTask, TimeUnit, TimeoutException }
import scala.concurrent.duration.*
import scala.util.Using

/** Reads a JWT-SVID from the SPIFFE Workload API. A new connection per fetch, so a rotated SVID is picked up. */
final class SpiffeIdentityReader extends SocketIdentityReader:

  override def provider(socket: Option[String], audience: String): IdentityTokenProvider =
    () => SpiffeIdentityReader.bounded(socket, audience, SpiffeIdentityReader.Timeout)(fetch(socket, audience))

  private def fetch(socket: Option[String], audience: String): String =
    val options = DefaultWorkloadApiClient.ClientOptions.builder()
    socket.foreach(options.spiffeSocketPath)
    Using.resource(DefaultWorkloadApiClient.newClient(options.build()))(_.fetchJwtSvid(audience).getToken)

private[spiffe] object SpiffeIdentityReader:

  val Timeout: FiniteDuration = 10.seconds

  private val Provider = ProviderId("workload-identity")

  /** Runs `fetch` on its own thread, so an agent that never answers cannot hang the caller. */
  def bounded(socket: Option[String], audience: String, timeout: FiniteDuration)(fetch: => String): Result[Secret] =
    def failure(reason: String) =
      val where = socket.getOrElse("SPIFFE_ENDPOINT_SOCKET")
      Left(AuthenticationError(Provider, s"cannot fetch a JWT-SVID for audience $audience from $where: $reason"))

    val task   = new FutureTask[String](() => fetch)
    val worker = new Thread(task, "llm4s-spiffe-fetch")
    worker.setDaemon(true)
    worker.start()
    try Right(Secret.unregistered(task.get(timeout.toMillis, TimeUnit.MILLISECONDS)))
    catch
      case _: TimeoutException =>
        val _ = task.cancel(true)
        failure(s"no answer within $timeout")
      case e: ExecutionException => failure(e.getCause.getClass.getSimpleName)
      case _: InterruptedException =>
        val _ = task.cancel(true)
        Thread.currentThread().interrupt()
        failure("interrupted")
