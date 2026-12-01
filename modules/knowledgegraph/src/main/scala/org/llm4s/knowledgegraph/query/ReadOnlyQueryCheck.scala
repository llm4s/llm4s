package org.llm4s.knowledgegraph.query

import scala.util.matching.Regex

/**
 * Finds the clauses of a Cypher, Gremlin or SPARQL query that can write, so a model-written query is refused before
 * anything runs it (#2982). String literals, quoted identifiers, IRIs and comments are blanked out first, so a write
 * keyword inside a value (`{name: 'DELETE me'}`) is not one. A quoted name in a place that can call or name code is
 * refused rather than blanked: Groovy's `g.V().'drop'()`, Cypher's `` `apoc`.`do`.when(...) `` and an interpolated
 * Groovy string (`"${...}"`) are all refused. Cypher and SPARQL are checked against a list of write clauses; Gremlin,
 * whose Groovy can call any JVM method, against an allowlist of read-only steps.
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
  // A literal or comment with no end, or a Groovy triple-quoted string: the scanner cannot tell where code resumes, so
  // the query is refused rather than blanked to its end
  private val Unreadable = '\u0004'

  private val UnreadableProblem = "an unterminated string or comment, or a Groovy triple-quoted string"

  /** Cypher's write clauses. A keyword followed by `:` is a map key (`{set: 1}`), not a clause. */
  private val CypherWrites: Regex =
    ("""(?i)(?<![\w.$:])(CREATE|MERGE|DELETE|DETACH|SET|REMOVE|DROP|CALL|FOREACH|LOAD\s+CSV|USE|ALTER|GRANT|DENY|""" +
      """REVOKE|RENAME|START|STOP|TERMINATE|INSERT|ENABLE|DEALLOCATE|REALLOCATE)\b(?!\s*:)""").r

  /** APOC holds procedures and functions that write or run Cypher (`apoc.cypher.*`, `apoc.do.*`): all refused. */
  private val CypherCode: Regex = """(?i)(?<![\w$])apoc\s*\.""".r

  /** A backtick-quoted name used as a namespace or called as a function. */
  private val CypherQuotedCall: Regex = s"$QuotedName\\s*[.(]".r

  // Gremlin is checked against an allowlist (#2982): a blocklist over Groovy, which can call any JVM method, always
  // misses one (`g.V().next().remove()`). Every name must be a read-only step, a predicate or an enum constant.

  /** The read-only traversal steps a `.name` may call. */
  private val GremlinSteps: Set[String] = Set(
    "has",
    "hasLabel",
    "hasId",
    "hasKey",
    "hasValue",
    "hasNot",
    "V",
    "E",
    "out",
    "in",
    "both",
    "outE",
    "inE",
    "bothE",
    "outV",
    "inV",
    "bothV",
    "otherV",
    "values",
    "valueMap",
    "elementMap",
    "properties",
    "id",
    "label",
    "key",
    "value",
    "count",
    "limit",
    "range",
    "skip",
    "tail",
    "order",
    "by",
    "dedup",
    "where",
    "filter",
    "not",
    "and",
    "or",
    "is",
    "path",
    "simplePath",
    "cyclicPath",
    "repeat",
    "times",
    "until",
    "emit",
    "select",
    "as",
    "project",
    "group",
    "groupCount",
    "fold",
    "unfold",
    "coalesce",
    "choose",
    "optional",
    "union",
    "constant",
    "identity",
    "math",
    "min",
    "max",
    "sum",
    "mean",
    "local",
    "toList",
    "next",
    "hasNext",
    "explain"
  )

  private val GremlinPredicates: Set[String] = Set(
    "within",
    "without",
    "gt",
    "gte",
    "lt",
    "lte",
    "eq",
    "neq",
    "between",
    "inside",
    "outside",
    "startingWith",
    "containing",
    "endingWith",
    "notStartingWith",
    "notContaining",
    "notEndingWith",
    "regex",
    "notRegex"
  )

  /** What may follow `Owner.`: predicates on P and TextP, the constants of T, Order, Scope and Column. */
  private val GremlinMembers: Map[String, Set[String]] = Map(
    "P"      -> GremlinPredicates,
    "TextP"  -> GremlinPredicates,
    "T"      -> Set("id", "label", "key", "value"),
    "Order"  -> Set("asc", "desc", "shuffle"),
    "Scope"  -> Set("local", "global"),
    "Column" -> Set("keys", "values")
  )

  /** Names that may stand alone: predicates, constants, their owners, anonymous traversals (`__`) and literals. */
  private val GremlinBare: Set[String] =
    GremlinPredicates ++ GremlinMembers.keySet ++ GremlinMembers.values.flatten ++
      Set("__", "true", "false", "null")

  // A number is a numeric literal only (digits, one fraction, an exponent, a type suffix), so `0.class.name` is the
  // number 0 and then member calls, each checked, never one token
  private val GremlinToken: Regex =
    """[A-Za-z_][\w]*|\d[\d_]*(?:\.\d[\d_]*)?(?:[eE][+-]?\d+)?[lLiIfFdDgG]?|\S""".r

  /**
   * What makes a Gremlin query more than a read: empty when it is one or more `;`-separated traversals from `g.`,
   * whose every name is an allowed step, predicate or constant, and whose only punctuation is `.`, `(`, `)`, `,`, `[`,
   * `]` and `-`, with string literals blanked. A newline does not end a statement, so a second statement on its own
   * line is a bare name other than `g`, and refused.
   */
  private def gremlinProblems(code: String): Seq[String] =
    code.split(';').toSeq.filter(_.trim.nonEmpty) match {
      case Seq() => Seq("an empty script")
      case statements =>
        statements.flatMap { statement =>
          val tokens = GremlinToken.findAllIn(statement).toVector
          val start  = if (tokens.take(2) == Vector("g", ".")) Nil else Seq("a statement that does not start with g.")
          start ++ tokens.indices.drop(2).flatMap { i =>
            val t        = tokens(i)
            val prev     = tokens(i - 1)
            val isName   = t.head.isLetter || t.head == '_'
            val isNumber = t.head.isDigit
            if (prev == ".") {
              val owner = tokens(i - 2)
              if (!isName) Some(if (t.head == StringMark) "a quoted method call" else s"'.$t'")
              else if (GremlinMembers.contains(owner)) Option.unless(GremlinMembers(owner).contains(t))(s"$owner.$t")
              else Option.unless(GremlinSteps.contains(t))(s".$t")
            } else if (isName) Option.unless(GremlinBare.contains(t))(t)
            else if (isNumber || t.head == StringMark || ".(),[]-".contains(t.head)) None
            else if (t.head == Interpolate) Some("""a "..." string holding $ (a Groovy GString)""")
            else if (t.head == Unreadable) Some(UnreadableProblem)
            else Some(s"'$t'")
          }
        }
    }

  private val SparqlWrites: Regex =
    """(?i)(?<![\w?$:\-])(INSERT|DELETE|LOAD|CLEAR|CREATE|DROP|COPY|MOVE|ADD|SERVICE)\b(?![:\-])""".r

  /**
   * A prefixed name, `prefix:local` or `:local`, whose local part may hold `-`, `.`, `:` and `%xx` (SPARQL 1.1's
   * PN_LOCAL): one token, never a keyword, so `ex:has-service` names no `SERVICE`.
   */
  private val SparqlPrefixedName: Regex = """(?<![\w?$])(?:[A-Za-z][\w.\-]*)?:[\w\-.:%]*""".r

  /** The write clauses found in `query`, as written, in order; empty for a query that only reads. */
  def writeClauses(language: QueryLanguage, query: String): Seq[String] =
    query.find(unusual) match {
      case Some(c) => Seq(f"the character U+${c.toInt}%04X (languages disagree on whether it ends a line or a token)")
      case None    => clauses(language, query)
    }

  /**
   * A character the languages read differently: a NUL, another control character but tab, CR and LF (U+000B and
   * U+000C among them), U+0085, U+2028, U+2029, and any space but the ASCII one (U+00A0, U+3000, ...). A query holding
   * one, even inside a string, is refused.
   */
  private def unusual(c: Char): Boolean =
    (c != '\t' && c != '\r' && c != '\n' && (Character.isISOControl(c) || c == '\u2028' || c == '\u2029')) ||
      (c != ' ' && Character.isSpaceChar(c))

  /** A line ends at CR or LF, as all three languages agree (CRLF is CR then LF). */
  private def isLineBreak(c: Char): Boolean = c == '\r' || c == '\n'

  /** The index of the line break at or after `from`, or the query's length. */
  private def lineEnd(query: String, from: Int): Int = {
    var j = from
    while (j < query.length && !isLineBreak(query.charAt(j))) j += 1
    j
  }

  private def clauses(language: QueryLanguage, query: String): Seq[String] = language match {
    case QueryLanguage.Cypher =>
      val code = blank(query, cypher = true)
      Option.when(code.contains(Unreadable))(UnreadableProblem).toSeq ++
        CypherWrites.findAllMatchIn(code).map(_.group(1)).toSeq ++
        CypherCode.findAllMatchIn(code).map(_ => "an APOC call").toSeq ++
        CypherQuotedCall.findAllMatchIn(code).map(_ => "a backtick-quoted function or namespace").toSeq
    case QueryLanguage.Gremlin =>
      gremlinProblems(blank(query, cypher = false))
    case QueryLanguage.SPARQL =>
      // SPARQL reads \u and \U escapes anywhere in a query before it tokenizes it, so one can hide a keyword or end a
      // string early: refused wherever it appears
      val escapes    = if ("""\\[uU]""".r.findFirstIn(query).isDefined) Seq("""a \u escape""") else Nil
      val blanked    = blankSparql(query)
      val unreadable = Option.when(blanked.contains(Unreadable))(UnreadableProblem).toSeq
      // Outside strings and IRIs a backslash is only a prefixed name's escape (ex:a\-b): refused rather than read
      val slashes = Option.when(blanked.contains('\\'))("a backslash outside a string").toSeq
      val code    = SparqlPrefixedName.replaceAllIn(blanked, m => " " * m.matched.length)
      escapes ++ unreadable ++ slashes ++ SparqlWrites.findAllMatchIn(code).map(_.group(1)).toSeq
  }

  /**
   * `query` with string literals (`'...'`, `"..."`, with backslash escapes), backquoted identifiers, `//` and
   * `/* */` comments blanked: a literal becomes its marker followed by spaces, a comment spaces, so only code is
   * left. Cypher and Gremlin (Groovy) share these forms; a literal or block comment with no end leaves the
   * `Unreadable` marker, which refuses the query, and a line comment ends at CR or LF.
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
      if (!cypher && (c == '\'' || c == '"') && query.startsWith(s"$c$c$c", i)) {
        // Groovy's triple-quoted strings are not scanned: in '''a'true''' a quote inside would hide where the string
        // ends. (Slashy and dollar-slashy strings are refused too: '/' and '$' are not allowed punctuation.)
        fill(n, Some(Unreadable))
      } else if (c == '\'' || c == '"' || (cypher && c == '`')) {
        var j = i + 1
        // A Groovy single- or double-quoted string ends on its line
        while (j < n && query.charAt(j) != c && (cypher || !isLineBreak(query.charAt(j))))
          j += (if (query.charAt(j) == '\\' && c != '`') 2 else 1)
        if (j >= n || query.charAt(j) != c) fill(n, Some(Unreadable))
        else {
          val end = j + 1
          val mark =
            if (c == '`') QuotedName
            else if (!cypher && c == '"' && query.substring(i, end).contains('$')) Interpolate
            else StringMark
          fill(end, Some(mark))
        }
      } else if (c == '/' && i + 1 < n && query.charAt(i + 1) == '/') {
        fill(lineEnd(query, i), None)
      } else if (c == '/' && i + 1 < n && query.charAt(i + 1) == '*') {
        val end = query.indexOf("*/", i + 2)
        if (end < 0) fill(n, Some(Unreadable)) else fill(end + 2, None)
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
        // A long string ('''...''' or """...""") may hold newlines and quotes; a short one ends on its line. Escapes
        // are skipped in both. A string with no end refuses the query rather than blanking it.
        val triple = query.startsWith(s"$c$c$c", i)
        var j      = if (triple) i + 3 else i + 1
        def closed = if (triple) query.startsWith(s"$c$c$c", j) else query.charAt(j) == c
        while (j < n && !closed && (triple || !isLineBreak(query.charAt(j))))
          j += (if (query.charAt(j) == '\\') 2 else 1)
        if (j >= n || !closed) { out.append(Unreadable); i += 1; fill(n) }
        else fill(j + (if (triple) 3 else 1))
      } else if (c == '<') {
        // An IRI has no spaces; a '<' followed by one is a comparison
        var j = i + 1
        // IRIREF excludes <>"{}|^`\ and every character up to U+0020
        while (j < n && query.charAt(j) > ' ' && !"<>\"{}|^`\\".contains(query.charAt(j))) j += 1
        if (j < n && query.charAt(j) == '>') fill(j + 1)
        else { out.append(c); i += 1 }
      } else if (c == '#') {
        fill(lineEnd(query, i))
      } else {
        out.append(c)
        i += 1
      }
    }
    out.toString
  }
}
