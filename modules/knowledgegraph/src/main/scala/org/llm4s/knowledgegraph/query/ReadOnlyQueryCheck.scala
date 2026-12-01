package org.llm4s.knowledgegraph.query

import scala.util.matching.Regex

/**
 * Finds the clauses of a Cypher, Gremlin or SPARQL query that can write, so a model-written query is refused before
 * anything runs it (#2982). String literals, quoted identifiers, IRIs and comments are blanked out first, so a write
 * keyword inside a value (`{name: 'DELETE me'}`) is not one. A quoted name in a place that can call or name code is
 * refused rather than blanked: Groovy's `g.V().'drop'()`, Cypher's `` `apoc`.`do`.when(...) `` and an interpolated
 * Groovy string (`"${...}"`) are all refused.
 *
 * It is a lexical check, not a parser, and it is conservative: it refuses some read-only queries (a procedure `CALL`,
 * any APOC call, a Gremlin lambda, a SPARQL `SERVICE`) and cannot vouch for every dialect's extensions. Run a
 * generated query in a read-only transaction, or as a user that can only read, as well.
 */
private[query] object ReadOnlyQueryCheck {

  // What a blanked literal leaves behind: one marker, then spaces. Neither marker is a word character, so a marker
  // never joins a keyword or an identifier.
  private val StringMark  = '\u0001'
  private val QuotedName  = '\u0002' // a Cypher backtick identifier
  private val Interpolate = '\u0003' // a Groovy double-quoted string holding `$`: a GString runs code

  private val CypherWrites: Regex =
    ("""(?i)(?<![\w.$:])(CREATE|MERGE|DELETE|DETACH|SET|REMOVE|DROP|CALL|FOREACH|LOAD\s+CSV|USE|ALTER|GRANT|DENY|""" +
      """REVOKE|RENAME|START|STOP|TERMINATE)\b(?!\s*:)""").r // `{set: 1}` is a map key

    /** APOC holds procedures and functions that write or run Cypher (`apoc.cypher.*`, `apoc.do.*`): all refused. */
  private val CypherCode: Regex = """(?i)(?<![\w$])apoc\s*\.""".r

  /** A backtick-quoted name used as a namespace or called as a function. */
  private val CypherQuotedCall: Regex = s"$QuotedName\\s*[.(]".r

  // Steps that write or reach outside the traversal, and source options (with*) that configure it
  private val GremlinWrites: Regex =
    ("""(?<![\w$])(addV|addE|drop|property|mergeV|mergeE|io|read|write|sideEffect|call|tx|inject|program|""" +
      """with|withSideEffect|withStrategies|withoutStrategies|withComputer|withBulk|withSack|withPath)\s*\(""").r

  // What a Gremlin-Groovy script can reach beyond the traversal: closures ({ }), several statements (;), method
  // pointers (.&), unicode escapes in code (drop), and the JVM (new, System, Runtime, ...)
  private val GremlinEscapes: Regex =
    """(?<![\w$])(new|System|Runtime|Thread|Class|ProcessBuilder|evaluate|execute|getClass|class|this|binding)\b|[{};\\]|\.\s*&""".r

  /** Groovy's quoted method call, `x.'drop'()`, names any method: refused. */
  private val GremlinQuotedCall: Regex = s"\\.\\s*$StringMark\\s*\\(".r

  private val SparqlWrites: Regex =
    """(?i)(?<![\w?$:\-])(INSERT|DELETE|LOAD|CLEAR|CREATE|DROP|COPY|MOVE|ADD|SERVICE)\b(?![:\-])""".r

  /**
   * A prefixed name, `prefix:local` or `:local`, whose local part may hold `-`, `.`, `:` and `%xx` (SPARQL 1.1's
   * PN_LOCAL): one token, never a keyword, so `ex:has-service` names no `SERVICE`.
   */
  private val SparqlPrefixedName: Regex = """(?<![\w?$])(?:[A-Za-z][\w.\-]*)?:[\w\-.:%]*""".r

  /** The write clauses found in `query`, as written, in order; empty for a query that only reads. */
  def writeClauses(language: QueryLanguage, query: String): Seq[String] = language match {
    case QueryLanguage.Cypher =>
      val code = blank(query, cypher = true)
      CypherWrites.findAllMatchIn(code).map(_.group(1)).toSeq ++
        CypherCode.findAllMatchIn(code).map(_ => "an APOC call").toSeq ++
        CypherQuotedCall.findAllMatchIn(code).map(_ => "a backtick-quoted function or namespace").toSeq
    case QueryLanguage.Gremlin =>
      val code    = blank(query, cypher = false)
      val steps   = GremlinWrites.findAllMatchIn(code).map(m => s"${m.group(1)}(").toSeq
      val escapes = GremlinEscapes.findAllMatchIn(code).map(_.matched.trim).toSeq
      val quoted  = GremlinQuotedCall.findAllMatchIn(code).map(_ => "a quoted method call").toSeq
      val gstring = if (code.contains(Interpolate)) Seq("""a "..." string holding $ (a Groovy GString)""") else Nil
      val start   = if (code.trim.startsWith("g.")) Nil else Seq("a script that does not start with g.")
      start ++ steps ++ escapes ++ quoted ++ gstring
    case QueryLanguage.SPARQL =>
      // SPARQL reads \u and \U escapes anywhere in a query before it tokenizes it, so one can hide a keyword or end a
      // string early: refused wherever it appears
      val escapes = if ("""\\[uU]""".r.findFirstIn(query).isDefined) Seq("""a \u escape""") else Nil
      val code    = SparqlPrefixedName.replaceAllIn(blankSparql(query), m => " " * m.matched.length)
      escapes ++ SparqlWrites.findAllMatchIn(code).map(_.group(1)).toSeq
  }

  /**
   * `query` with string literals (`'...'`, `"..."`, with backslash escapes), backquoted identifiers, `//` and
   * `/* */` comments blanked: a literal becomes its marker followed by spaces, a comment spaces, so only code is
   * left. Cypher and Gremlin (Groovy) share these forms; an unterminated literal blanks to the end.
   */
  private def blank(query: String, cypher: Boolean): String = {
    val out = new StringBuilder(query.length)
    var i   = 0
    val n   = query.length
    def fill(to: Int, mark: Option[Char]): Unit = {
      mark.foreach(m => if (i < n) { out.append(m); i += 1 })
      while (i < to && i < n) { out.append(' '); i += 1 }
    }
    while (i < n) {
      val c = query.charAt(i)
      if (c == '\'' || c == '"' || (cypher && c == '`')) {
        var j = i + 1
        while (j < n && query.charAt(j) != c) j += (if (query.charAt(j) == '\\' && c != '`') 2 else 1)
        val end = math.min(n, j + 1)
        val mark =
          if (c == '`') QuotedName
          else if (!cypher && c == '"' && query.substring(i, end).contains('$')) Interpolate
          else StringMark
        fill(end, Some(mark))
      } else if (c == '/' && i + 1 < n && query.charAt(i + 1) == '/') {
        val end = query.indexOf('\n', i)
        fill(if (end < 0) n else end, None)
      } else if (c == '/' && i + 1 < n && query.charAt(i + 1) == '*') {
        val end = query.indexOf("*/", i + 2)
        fill(if (end < 0) n else end + 2, None)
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
