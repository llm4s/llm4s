package org.llm4s.vectorstore

import org.llm4s.util.Redaction

import java.sql.{ BatchUpdateException, SQLException }

/**
 * What the Postgres stores report of a failed call: the server's error, without the row it failed on (#4367).
 *
 * pgjdbc can quote the row in two places. The message of a failed batch is the whole statement with its parameters
 * filled in, and the server's own error is chained behind it. That error can quote the row as well, in the lines after
 * its first one: `Detail: Failing row contains (...)`, or `Where: JSON data, line 1: {...`.
 *
 * It uses only `java.sql`, and is in core, beside [[PostgresVectorHelpers]], because the Postgres modules share it and
 * must not depend on each other.
 */
private[llm4s] object PgErrors {

  /** The first line of the server's error, with every registered credential redacted. */
  def message(e: Throwable): String =
    Option(withoutRow(e).getMessage).map(Redaction.scrubKnown).getOrElse(e.getClass.getName)

  /** `e` as an error may carry it as its cause: with the SQLSTATE and the stack trace, but without the row. */
  def withoutRow(e: Throwable): Throwable = e match {
    case batch: BatchUpdateException if batch.getNextException != null => firstLine(batch.getNextException)
    case sql: SQLException                                             => firstLine(sql)
    case other                                                         => other
  }

  private def firstLine(e: SQLException): SQLException =
    Option(e.getMessage).flatMap(_.linesIterator.nextOption()).filter(_ != e.getMessage).fold(e) { line =>
      val short = new SQLException(line, e.getSQLState, e.getErrorCode)
      short.setStackTrace(e.getStackTrace)
      short
    }
}
