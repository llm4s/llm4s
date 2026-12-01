package org.llm4s.knowledgegraph.query

import scala.util.matching.Regex

/**
 * Finds the clauses of a Cypher, Gremlin or SPARQL query that can write, so a model-written query is refused before
 * anything runs it (#2982). String literals, quoted identifiers, IRIs and comments are blanked out first, so a write
 * keyword inside a value (`{name: 'DELETE me'}`) is not one.
 *
 * It is a lexical check, not a parser: it refuses some read-only queries (a procedure `CALL`, a Gremlin lambda) and
 * cannot vouch for every dialect's extensions. Run a generated query in a read-only transaction, or as a user that
 * can only read, as well.
 */
private[query] object ReadOnlyQueryCheck {

  private val CypherWrites: Regex =
    """(?i)(?<![\w.$:])(CREATE|MERGE|DELETE|DETACH|SET|REMOVE|DROP|CALL|FOREACH|LOAD\s+CSV|ALTER|GRANT|DENY|REVOKE|RENAME)\b""".r

  // Steps that write, plus what a Gremlin script can reach beyond the traversal: lambdas ({ }), several statements
  // (;), and the JVM (new, System, Runtime, ...)
  private val GremlinWrites: Regex =
    """(?<![\w$])(addV|addE|drop|property|mergeV|mergeE|io|sideEffect|call|tx)\s*\(""".r

  private val GremlinEscapes: Regex =
    """(?<![\w$])(new|System|Runtime|Thread|Class|ProcessBuilder|evaluate|execute|getClass|class)\b|[{};]""".r

  private val SparqlWrites: Regex =
    """(?i)(?<![\w?$:])(INSERT|DELETE|LOAD|CLEAR|CREATE|DROP|COPY|MOVE|ADD)\b(?!:)""".r

  /** The write clauses found in `query`, as written, in order; empty for a query that only reads. */
  def writeClauses(language: QueryLanguage, query: String): Seq[String] = language match {
    case QueryLanguage.Cypher =>
      CypherWrites.findAllMatchIn(blank(query, cypher = true)).map(_.group(1)).toSeq
    case QueryLanguage.Gremlin =>
      val code    = blank(query, cypher = false)
      val steps   = GremlinWrites.findAllMatchIn(code).map(m => s"${m.group(1)}(").toSeq
      val escapes = GremlinEscapes.findAllMatchIn(code).map(_.matched).toSeq
      val start   = if (code.trim.startsWith("g.")) Nil else Seq("a script that does not start with g.")
      start ++ steps ++ escapes
    case QueryLanguage.SPARQL =>
      SparqlWrites.findAllMatchIn(blankSparql(query)).map(_.group(1)).toSeq
  }

  /**
   * `query` with string literals (`'...'`, `"..."`, with backslash escapes), backquoted identifiers, `//` and
   * `/* */` comments replaced by spaces, so only code is left. Cypher and Gremlin (Groovy) share these forms; an
   * unterminated literal blanks to the end.
   */
  private def blank(query: String, cypher: Boolean): String = {
    val out                 = new StringBuilder(query.length)
    var i                   = 0
    val n                   = query.length
    def fill(to: Int): Unit = while (i < to && i < n) { out.append(' '); i += 1 }
    while (i < n) {
      val c = query.charAt(i)
      if (c == '\'' || c == '"' || (cypher && c == '`')) {
        var j = i + 1
        while (j < n && query.charAt(j) != c) j += (if (query.charAt(j) == '\\' && c != '`') 2 else 1)
        fill(math.min(n, j + 1))
      } else if (c == '/' && i + 1 < n && query.charAt(i + 1) == '/') {
        val end = query.indexOf('\n', i)
        fill(if (end < 0) n else end)
      } else if (c == '/' && i + 1 < n && query.charAt(i + 1) == '*') {
        val end = query.indexOf("*/", i + 2)
        fill(if (end < 0) n else end + 2)
      } else {
        out.append(c)
        i += 1
      }
    }
    out.toString
  }

  /** SPARQL's forms: string literals (single, double, and their triple-quoted variants), `<IRI>`s and `#` comments. */
  private def blankSparql(query: String): String = {
    val out                 = new StringBuilder(query.length)
    var i                   = 0
    val n                   = query.length
    def fill(to: Int): Unit = while (i < to && i < n) { out.append(' '); i += 1 }
    while (i < n) {
      val c = query.charAt(i)
      if (c == '\'' || c == '"') {
        val triple = query.startsWith(s"$c$c$c", i)
        if (triple) {
          val end = query.indexOf(s"$c$c$c", i + 3)
          fill(if (end < 0) n else end + 3)
        } else {
          var j = i + 1
          while (j < n && query.charAt(j) != c && query.charAt(j) != '\n') j += (if (query.charAt(j) == '\\') 2 else 1)
          fill(math.min(n, j + 1))
        }
      } else if (c == '<') {
        // An IRI has no spaces; a '<' followed by one is a comparison
        var j = i + 1
        while (j < n && !"<>\"{}|^`\\ \t\r\n".contains(query.charAt(j))) j += 1
        if (j < n && query.charAt(j) == '>') fill(j + 1)
        else { out.append(c); i += 1 }
      } else if (c == '#') {
        val end = query.indexOf('\n', i)
        fill(if (end < 0) n else end)
      } else {
        out.append(c)
        i += 1
      }
    }
    out.toString
  }
}
