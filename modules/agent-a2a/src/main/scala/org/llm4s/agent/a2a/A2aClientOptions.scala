package org.llm4s.agent.a2a

import org.llm4s.annotation.Experimental
import org.llm4s.error.ValidationError
import org.llm4s.types.Result

import scala.concurrent.duration.{ DurationInt, FiniteDuration }

/**
 * How an [[A2aClient]] calls a remote agent. `toString` names the headers and leaves their values out.
 *
 * @param headers           sent with every request, the one for the card included: this is where the application puts a
 *                          credential. The value of a header with a credential's name (`Authorization`, `X-API-Key`, ...)
 *                          is also masked in the errors the client returns.
 * @param allowedOrigins    origins, such as `https://a2a.example.com`, that the card may name as the agent's endpoint
 *                          besides the one it was fetched from. The [[headers]] are sent there.
 * @param allowInsecureHttp take plain `http` from any host. Off, it is taken only from a loopback one.
 * @param requestTimeout    the limit of a short request: the card, `GetTask` and `CancelTask`.
 * @param idleTimeout       how long a stream may be silent before it counts as lost. Keep it above the server's
 *                          keep-alive, which is 15 seconds for many.
 * @param callTimeout       how long one message may take in all. It is looked at whenever the stream delivers something,
 *                          so a call can last up to one [[idleTimeout]] longer.
 * @param maxCardBytes      the longest agent card read.
 * @param maxResponseBytes  the most read of one response, a whole stream included, which also bounds the answer.
 */
@Experimental
final case class A2aClientOptions private (
  headers: Map[String, String],
  allowedOrigins: Set[String],
  allowInsecureHttp: Boolean,
  requestTimeout: FiniteDuration,
  idleTimeout: FiniteDuration,
  callTimeout: FiniteDuration,
  maxCardBytes: Int,
  maxResponseBytes: Int
):
  def withHeaders(value: Map[String, String]): A2aClientOptions   = copy(headers = value)
  def withAllowedOrigins(value: Set[String]): A2aClientOptions    = copy(allowedOrigins = value)
  def withAllowInsecureHttp(value: Boolean): A2aClientOptions     = copy(allowInsecureHttp = value)
  def withRequestTimeout(value: FiniteDuration): A2aClientOptions = copy(requestTimeout = value)
  def withIdleTimeout(value: FiniteDuration): A2aClientOptions    = copy(idleTimeout = value)
  def withCallTimeout(value: FiniteDuration): A2aClientOptions    = copy(callTimeout = value)
  def withMaxCardBytes(value: Int): A2aClientOptions              = copy(maxCardBytes = value)
  def withMaxResponseBytes(value: Int): A2aClientOptions          = copy(maxResponseBytes = value)

  override def toString: String =
    s"A2aClientOptions(headers=${headers.keys.toVector.sorted.mkString("[", ", ", "]")}, " +
      s"allowedOrigins=$allowedOrigins, allowInsecureHttp=$allowInsecureHttp, requestTimeout=$requestTimeout, " +
      s"idleTimeout=$idleTimeout, callTimeout=$callTimeout, maxCardBytes=$maxCardBytes, " +
      s"maxResponseBytes=$maxResponseBytes)"

  /** These options, or every problem with them. A header is named, its value is not. */
  private[a2a] def validated: Result[A2aClientOptions] =
    val limits = Vector(
      "requestTimeout"   -> requestTimeout.toNanos,
      "idleTimeout"      -> idleTimeout.toNanos,
      "callTimeout"      -> callTimeout.toNanos,
      "maxCardBytes"     -> maxCardBytes.toLong,
      "maxResponseBytes" -> maxResponseBytes.toLong
    )
    val problems = limits.collect { case (name, value) if value <= 0 => s"$name must be positive" } ++
      allowedOrigins.toVector.filter(Origin.of(_).isEmpty).map(o => s"allowedOrigins has '$o', which is no origin") ++
      headers.toVector.collect {
        case (name, value) if value.exists(_.isControl) => s"header '$name' has a control character in its value"
      }
    if problems.isEmpty then Right(this) else Left(ValidationError("a2a.clientOptions", problems.mkString("; ")))

@Experimental
object A2aClientOptions:

  /** No headers, the card's own origin only, https, and the default limits of [[apply]]. */
  val default: A2aClientOptions = apply()

  def apply(
    headers: Map[String, String] = Map.empty,
    allowedOrigins: Set[String] = Set.empty,
    allowInsecureHttp: Boolean = false,
    requestTimeout: FiniteDuration = 10.seconds,
    idleTimeout: FiniteDuration = 1.minute,
    callTimeout: FiniteDuration = 10.minutes,
    maxCardBytes: Int = 1024 * 1024,
    maxResponseBytes: Int = 16 * 1024 * 1024
  ): A2aClientOptions =
    new A2aClientOptions(
      headers,
      allowedOrigins,
      allowInsecureHttp,
      requestTimeout,
      idleTimeout,
      callTimeout,
      maxCardBytes,
      maxResponseBytes
    )
