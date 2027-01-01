package org.llm4s.vectorstore

import com.zaxxer.hikari.{ HikariConfig, HikariDataSource }
import org.llm4s.error.ProcessingError
import org.llm4s.security.Secret
import org.llm4s.types.Result
import org.llm4s.util.Redaction

import javax.sql.DataSource
import scala.util.Try

/** How the Postgres stores and indexes open a pool they share, and release a `javax.sql.DataSource` they own. */
private[llm4s] object PgDataSources {

  /**
   * A pool for several stores of one pipeline, larger than a single store's own. Its caller closes it. A failure is a
   * `ProcessingError` of `operation`, with no password in it.
   */
  def openShared(jdbcUrl: String, user: String, password: Secret, operation: String): Result[HikariDataSource] = {
    JdbcUrlCredentials.register(jdbcUrl)
    Try {
      val config = new HikariConfig()
      config.setJdbcUrl(jdbcUrl)
      config.setUsername(user)
      config.setPassword(password.reveal)
      config.setMaximumPoolSize(20)
      config.setMinimumIdle(2)
      config.setConnectionTimeout(HikariDefaults.ConnectionTimeout.toMillis)
      config.setIdleTimeout(HikariDefaults.IdleTimeout.toMillis)
      config.setMaxLifetime(HikariDefaults.MaxLifetime.toMillis)
      config.addDataSourceProperty(PgErrors.DetailProperty, "false")
      new HikariDataSource(config)
    }.toEither.left.map(e =>
      ProcessingError(operation, s"Failed to create connection pool: ${Redaction.scrubKnown(e.getMessage)}")
    )
  }

  /**
   * Closes `dataSource`, a pool the caller of this method owns, if it can be closed: HikariCP's pool is
   * `AutoCloseable`, while a plain `DataSource` such as pgjdbc's `PGSimpleDataSource` holds no connections to release.
   * Never call it on a caller-owned pool.
   */
  def closeOwned(dataSource: DataSource): Unit = dataSource match {
    case closeable: AutoCloseable => closeable.close()
    case _                        => ()
  }
}
