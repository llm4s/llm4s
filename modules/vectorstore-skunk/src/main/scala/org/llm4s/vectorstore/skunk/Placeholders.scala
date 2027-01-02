package org.llm4s.vectorstore.skunk

/** Rewrites the JDBC `?` placeholders of the shared filter SQL to PostgreSQL's `$n`. */
private[skunk] object Placeholders {

  /** `sql` with each `?` outside a quoted literal numbered from `first`; a `?` inside one is part of a regex. */
  def number(sql: String, first: Int): String = {
    val out    = new StringBuilder
    var next   = first
    var quoted = false
    sql.foreach {
      case '\'' =>
        quoted = !quoted
        out.append('\'')
      case '?' if !quoted =>
        out.append('$').append(next)
        next += 1
      case c => out.append(c)
    }
    out.toString
  }
}
