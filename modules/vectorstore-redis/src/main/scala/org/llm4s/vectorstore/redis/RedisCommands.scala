package org.llm4s.vectorstore.redis

import org.llm4s.error.{ AuthenticationError, LLMError, ProcessingError }
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.llm4s.types.Result
import org.llm4s.util.Redaction

import scala.annotation.tailrec
import scala.util.Try

/**
 * Running commands over a [[RedisConnection]] and reading their replies as `Result`s, for [[RedisKeywordIndex]]:
 * an error reply is a [[org.llm4s.error.ProcessingError]] naming `component`, or an
 * [[org.llm4s.error.AuthenticationError]] when the server refused the credentials.
 */
final private[redis] class RedisCommands(connection: RedisConnection, component: String) {

  import RedisVectorStore.{ command, scanPage, ScanCount }

  /** Runs a command whose error reply is a failure. */
  def run(operation: String, cmd: Seq[Array[Byte]]): Result[RedisReply] =
    connection.execute(cmd).flatMap {
      case RedisReply.Error(message) => Left(refused(operation, message))
      case reply                     => Right(reply)
    }

  /** Runs `commands` in one pipeline; the first error reply is the failure. */
  def pipeline(operation: String, commands: Seq[Seq[Array[Byte]]]): Result[Seq[RedisReply]] =
    connection.pipeline(commands).flatMap(replies => firstError(operation, replies).toLeft(replies))

  def firstError(operation: String, replies: Seq[RedisReply]): Option[LLMError] =
    replies.collectFirst { case RedisReply.Error(message) => refused(operation, message) }

  def integer(operation: String, reply: RedisReply): Result[Long] = reply match {
    case RedisReply.Integer(n) => Right(n)
    case other                 => Left(unexpected(operation, other.toString))
  }

  def refused(operation: String, message: String): LLMError =
    if (RedisCommands.AuthErrors.exists(p => message.startsWith(p)))
      AuthenticationError(ProviderId("redis"), s"Redis $operation refused: $message")
    else ProcessingError(component, s"Redis $operation failed: $message")

  def unexpected(operation: String, detail: String): LLMError =
    ProcessingError(component, s"Redis $operation returned an unexpected reply: $detail")

  /** `thunk`, a reply's parsing, with anything it throws as an unexpected reply. */
  def parse[A](operation: String)(thunk: => A): Result[A] =
    Try(thunk).toEither.left.map(e =>
      unexpected(operation, s"${e.getClass.getSimpleName}: ${Redaction.scrubKnown(e.getMessage)}")
    )

  /** Deletes every key matching the glob `pattern`, walking the keyspace with `SCAN`, and says how many it deleted. */
  def scanAndDelete(pattern: String): Result[Long] = {
    @tailrec
    def loop(cursor: String, deleted: Long): Result[Long] =
      run("scan", command("SCAN", cursor, "MATCH", pattern, "COUNT", ScanCount.toString))
        .flatMap(reply => parse("scan")(scanPage(reply)))
        .flatMap { case (next, keys) =>
          if (keys.isEmpty) Right((next, 0L))
          else run("delete", command("DEL", keys*)).flatMap(integer("delete", _)).map(n => (next, n))
        } match {
        case Left(error)      => Left(error)
        case Right(("0", n))  => Right(deleted + n)
        case Right((next, n)) => loop(next, deleted + n)
      }
    loop("0", 0L)
  }
}

private[redis] object RedisCommands {
  private val AuthErrors = Seq("NOAUTH", "WRONGPASS", "NOPERM")
}
