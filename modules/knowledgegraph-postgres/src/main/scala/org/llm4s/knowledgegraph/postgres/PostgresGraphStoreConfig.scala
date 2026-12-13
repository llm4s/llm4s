package org.llm4s.knowledgegraph.postgres

import org.llm4s.annotation.Experimental
import org.llm4s.error.ValidationError
import org.llm4s.types.Result

import scala.concurrent.duration._

/**
 * How a [[PostgresGraphStore]] uses its database (#2985).
 *
 *  - `schema`: the PostgreSQL schema its tables live in, `llm4s` by default, so the graph can share a database (and a
 *    schema) with pgvector RAG, agent memory and checkpoints; two graphs in two schemas never see each other. It is
 *    created if it does not exist. A lower-case SQL identifier: a letter or `_`, then letters, digits or `_`, at most
 *    63 characters.
 *  - `callTimeout`: how long one statement of a call may run in the database, or wait for a lock: it is set as the
 *    call's transaction-scoped `statement_timeout`, `lock_timeout` and `idle_in_transaction_session_timeout`, so a
 *    deep traversal fails at the bound, changing nothing, rather than holding its connection. It does not bound a
 *    call of many statements: a large `upsertAll`, sent 1000 rows to a statement, can take longer in total.
 *  - `connectionTimeout`: how long a call waits for a connection from the store's own pool (see
 *    [[PostgresGraphStore.open]]); at least 250 milliseconds, HikariCP's minimum. A caller-supplied pool keeps its
 *    own setting.
 *  - `maxPoolSize`: the size of the store's own pool, 1 to [[PostgresGraphStoreConfig.MaxPoolSize]]; ignored for a
 *    caller-supplied one.
 *
 * Durations are rounded up to whole milliseconds and must be positive and at most `Int.MaxValue` milliseconds. `apply`
 * and the `with*` setters throw `IllegalArgumentException` for an invalid value; [[PostgresGraphStoreConfig.of]]
 * returns a `ValidationError` instead.
 */
@Experimental
final case class PostgresGraphStoreConfig private (
  schema: String,
  callTimeout: FiniteDuration,
  connectionTimeout: FiniteDuration,
  maxPoolSize: Int
) {
  def withSchema(name: String): PostgresGraphStoreConfig =
    PostgresGraphStoreConfig(name, callTimeout, connectionTimeout, maxPoolSize)
  def withCallTimeout(timeout: FiniteDuration): PostgresGraphStoreConfig =
    PostgresGraphStoreConfig(schema, timeout, connectionTimeout, maxPoolSize)
  def withConnectionTimeout(timeout: FiniteDuration): PostgresGraphStoreConfig =
    PostgresGraphStoreConfig(schema, callTimeout, timeout, maxPoolSize)
  def withMaxPoolSize(size: Int): PostgresGraphStoreConfig =
    PostgresGraphStoreConfig(schema, callTimeout, connectionTimeout, size)
}

object PostgresGraphStoreConfig {

  /** The schema a store uses unless told otherwise, the one the other llm4s Postgres stores use. */
  val DefaultSchema: String = "llm4s"

  /** The largest pool a store opens: PostgreSQL's default `max_connections` is 100, so a pool past this is a typo. */
  val MaxPoolSize: Int = 1000

  private val Identifier = "[a-z_][a-z0-9_]{0,62}".r

  /** HikariCP refuses a connection timeout below 250 ms. */
  private val MinConnectionTimeout = 250.millis

  private def problems(
    schema: String,
    callTimeout: FiniteDuration,
    connectionTimeout: FiniteDuration,
    maxPoolSize: Int
  ): List[String] =
    List(
      Option.when(!Identifier.matches(schema))(
        s"schema must be a lower-case SQL identifier (a letter or _, then letters, digits or _, at most 63), was '$schema'"
      ),
      Option.when(callTimeout.length <= 0)(s"callTimeout must be positive, was $callTimeout"),
      Option.when(callTimeout > Int.MaxValue.toLong.millis)(
        s"callTimeout must be at most ${Int.MaxValue} milliseconds, was $callTimeout"
      ),
      Option.when(connectionTimeout < MinConnectionTimeout)(
        s"connectionTimeout must be at least $MinConnectionTimeout, was $connectionTimeout"
      ),
      Option.when(connectionTimeout > Int.MaxValue.toLong.millis)(
        s"connectionTimeout must be at most ${Int.MaxValue} milliseconds, was $connectionTimeout"
      ),
      Option.when(maxPoolSize < 1)(s"maxPoolSize must be at least 1, was $maxPoolSize"),
      Option.when(maxPoolSize > MaxPoolSize)(s"maxPoolSize must be at most $MaxPoolSize, was $maxPoolSize")
    ).flatten

  /** Throws `IllegalArgumentException` for an invalid setting; use [[of]] for untrusted input. */
  def apply(
    schema: String = DefaultSchema,
    callTimeout: FiniteDuration = 30.seconds,
    connectionTimeout: FiniteDuration = 5.seconds,
    maxPoolSize: Int = 10
  ): PostgresGraphStoreConfig = {
    val found = problems(schema, callTimeout, connectionTimeout, maxPoolSize)
    require(found.isEmpty, found.mkString("; "))
    new PostgresGraphStoreConfig(schema, callTimeout, connectionTimeout, maxPoolSize)
  }

  /** The configuration, or a `ValidationError` listing every invalid setting. */
  def of(
    schema: String = DefaultSchema,
    callTimeout: FiniteDuration = 30.seconds,
    connectionTimeout: FiniteDuration = 5.seconds,
    maxPoolSize: Int = 10
  ): Result[PostgresGraphStoreConfig] =
    problems(schema, callTimeout, connectionTimeout, maxPoolSize) match {
      case Nil   => Right(new PostgresGraphStoreConfig(schema, callTimeout, connectionTimeout, maxPoolSize))
      case found => Left(ValidationError("postgres-graph-store", found))
    }

  /** Schema `llm4s`, a 30 second call timeout, a 5 second connection timeout, a pool of 10. */
  val default: PostgresGraphStoreConfig = apply()
}
