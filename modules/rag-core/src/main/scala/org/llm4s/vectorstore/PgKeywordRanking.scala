package org.llm4s.vectorstore

import org.slf4j.Logger

import java.sql.{ Connection, PreparedStatement, ResultSet, Types }
import java.util.concurrent.atomic.AtomicBoolean
import scala.collection.mutable.ArrayBuffer
import scala.util.Using

/**
 * Keyword search that ranks by term rarity, in stock PostgreSQL (#4291), shared by [[PgKeywordIndex]] and
 * `PgSearchIndex`.
 *
 * `ts_rank_cd` does not know that a word is rare, so once a document need not hold every word, those repeating common
 * ones come first. Here a document's score is BM25's: over the query's terms, `idf * tf / (tf + k1 * (1 - b + b *
 * length / average length))`, where
 *  - a term's document frequency is PostgreSQL's own estimate, the most common lexemes `ANALYZE` (so autovacuum) keeps
 *    for a `tsvector` column or an index on one. Until the table has been analysed, its first [[SampleRows]] rows are
 *    counted instead;
 *  - `tf` is `ts_rank_cd` of that one term with every weight 1, which is the number of times it occurs;
 *  - `length` is the number of distinct lexemes, and the average is over the documents being ranked.
 *
 * Only so many documents are ranked: the rarest terms choose them ([[selection]]).
 */
private[llm4s] object PgKeywordRanking {

  /**
   * What is searched. Every string is SQL text, from validated identifiers.
   *
   * @param table the table, with columns `id`, `content` and `metadata`
   * @param tsVector the indexed `tsvector` column, or the indexed expression exactly as the index has it
   * @param statistics the relation whose statistics describe `tsVector`, and the column's name there if it has others
   * @param language the text search configuration
   */
  final case class Target(table: String, tsVector: String, statistics: (String, Option[String]), language: String)

  /** A `WHERE` condition and the binder of its parameters: it sets them from an index and returns the next free one. */
  final case class Condition(sql: String, bind: (Connection, PreparedStatement, Int) => Int)

  /** A query's terms, as written: words and phrases to find, and those after a `-`. */
  final case class Terms(wanted: Seq[String], excluded: Seq[String])

  /** A term as a `tsquery`, and the documents that hold it. */
  final case class Weighed(tsQuery: String, documents: Double, weight: Double)

  /**
   * Warns, once, that a table's statistics exist but the role searching it may not read them, so that every search
   * samples the table whatever `ANALYZE` does. PostgreSQL shows an index's statistics to the owner of its table only,
   * and those of a table with row-level security to nobody it applies to.
   */
  final class StatisticsWarning(logger: Logger) {
    private val warned = new AtomicBoolean(false)

    private[PgKeywordRanking] def check(conn: Connection, target: Target): Unit =
      if (!warned.get && hidden(conn, target) && warned.compareAndSet(false, true))
        logger.warn(
          s"The statistics of ${target.table} cannot be read by the database role that searches it. Which words of a " +
            s"query are rare is counted in the table's first $SampleRows rows on every search instead, which is slower " +
            "and less exact, and ANALYZE does not change that. Search as the role that owns the table, or as a member " +
            "of it."
        )
  }

  /** Rows read for document frequencies while there are no statistics to read. */
  private[vectorstore] val SampleRows = 1000

  /** The most terms of a query that count, the first ones: a page pasted as a query is not thousands of terms. */
  private[vectorstore] val MaxTerms = 64

  /** BM25's term frequency saturation, at its usual value. */
  private val K1 = 1.2

  /**
   * Splits a query as `websearch_to_tsquery` does: a balanced `"..."` is a phrase and an unpaired `"` is a space; `-`
   * before a word or phrase excludes it; the word `or` joins terms, which here are optional anyway, so it is dropped.
   */
  def terms(query: String): Terms = {
    val segments = query.split("\"", -1).toVector
    val paired =
      if (segments.size % 2 == 0) segments.dropRight(2) :+ (segments(segments.size - 2) + " " + segments.last)
      else segments
    val found = paired.zipWithIndex.flatMap {
      case (phrase, i) if i % 2 == 1 => Seq(phrase -> paired(i - 1).matches("(?s)(.*\\s)?-"))
      case (words, _) =>
        words.split("\\s+").toSeq.filterNot(_.equalsIgnoreCase("or")).map(w => w.stripPrefix("-") -> w.startsWith("-"))
    }
    val (excluded, wanted) = found.filter(_._1.exists(Character.isLetterOrDigit)).partition(_._2)
    Terms(wanted.map(_._1).distinct, excluded.map(_._1).distinct)
  }

  /**
   * The terms that choose which documents are ranked, given all of them rarest first, and those left out.
   *
   * A document holding `required` of `n` terms holds one of the `n - required + 1` rarest, so no other term need choose
   * any. Of those, the rarest are taken while together they match at most `maxCandidates` documents, and always one.
   */
  def selection(rarestFirst: Seq[Weighed], required: Int, maxCandidates: Int): (Seq[Weighed], Seq[Weighed]) = {
    val choosing = rarestFirst.take(rarestFirst.size - required + 1)
    val matched  = choosing.scanLeft(0.0)(_ + _.documents).drop(1)
    choosing.splitAt(matched.takeWhile(_ <= maxCandidates).size.max(1))
  }

  /**
   * The `topK` best documents for `query` that satisfy `condition`, or `None` when it has no term to rank by: it is
   * blank, holds only stop words, or only excludes.
   *
   * @param warning told when the table is sampled, to say so if its statistics are out of reach
   * @param snippetWords highlight the terms, in fragments of at most so many words
   */
  def search(
    conn: Connection,
    target: Target,
    query: String,
    topK: Int,
    options: PgKeywordSearchOptions,
    condition: Condition,
    warning: StatisticsWarning,
    snippetWords: Option[Int] = None
  ): Option[Seq[KeywordSearchResult]] = {
    val (wanted, excluded) = weigh(conn, target, terms(query), () => warning.check(conn, target))
    Option.when(wanted.nonEmpty) {
      val required = options.matching match {
        case KeywordMatch.AtLeast(n) => n.min(wanted.size)
        case KeywordMatch.AllTerms   => wanted.size
        case KeywordMatch.AnyTerm    => 1
      }
      val candidates      = options.maxCandidates.max(topK)
      val (chosen, spare) = selection(wanted, required, candidates)
      val run =
        rank(conn, target, wanted, required, topK, candidates, options.lengthNormalization, condition, snippetWords)

      val (best, averageLength) = run(and(or(chosen.map(_.tsQuery)), not(excluded)), None)
      if (best.size >= topK || spare.isEmpty) best
      else {
        // Too few documents hold a rare term, or the condition admits too few of them: the common terms choose the rest
        val others = and(or(spare.map(_.tsQuery)), not(chosen.map(_.tsQuery) ++ excluded))
        (best ++ run(others, averageLength)._1).sortBy(r => (-r.score, r.id)).take(topK)
      }
    }
  }

  private def or(queries: Seq[String]): String                  = queries.map(q => s"($q)").mkString(" | ")
  private def not(queries: Seq[String]): Option[String]         = Option.when(queries.nonEmpty)(s"!(${or(queries)})")
  private def and(query: String, other: Option[String]): String = other.fold(query)(o => s"($query) & $o")

  /**
   * The query's terms as `tsquery`s, the wanted ones (the first [[MaxTerms]]) weighed and rarest first. `onSample` runs
   * when there were no statistics to weigh them by.
   */
  private[llm4s] def weigh(
    conn: Connection,
    target: Target,
    terms: Terms,
    onSample: () => Unit = () => ()
  ): (Seq[Weighed], Seq[String]) = {
    val (relation, column) = target.statistics
    // A lexeme missing from the statistics is rarer than the rarest one kept. That is no bound when the table has few
    // distinct lexemes, all common, so it is also taken to be in under 0.5% of the documents.
    val sql =
      s"""WITH stats AS (
         |  SELECT s.most_common_elems::text::text[] AS elems, s.most_common_elem_freqs AS freqs
         |  FROM pg_class c
         |  JOIN pg_namespace n ON n.oid = c.relnamespace
         |  JOIN pg_stats s ON s.schemaname = n.nspname AND s.tablename = c.relname
         |  WHERE c.oid = to_regclass('$relation') AND s.most_common_elems IS NOT NULL
         |    ${column.fold("")(c => s"AND s.attname = '$c'")}
         |  LIMIT 1
         |), listed AS (
         |  SELECT e.lexeme, e.frequency FROM stats, unnest(elems, freqs) AS e(lexeme, frequency)
         |)
         |SELECT t.ord, q::text AS term, (SELECT reltuples FROM pg_class WHERE oid = to_regclass('${target.table}')) AS total,
         |  (SELECT min(coalesce(l.frequency, least(s.freqs[cardinality(s.elems) + 1], 0.005) / 2))
         |   FROM stats s
         |   CROSS JOIN unnest(tsvector_to_array(to_tsvector('${target.language}', t.word))) AS w(lexeme)
         |   LEFT JOIN listed l ON l.lexeme = w.lexeme) AS frequency
         |FROM unnest(?::text[]) WITH ORDINALITY AS t(word, ord), phraseto_tsquery('${target.language}', t.word) AS q
         |WHERE numnode(q) > 0
         |ORDER BY t.ord""".stripMargin

    val found =
      if (terms.wanted.isEmpty) Seq.empty
      else
        rows(conn, sql, terms.wanted ++ terms.excluded) { rs =>
          val frequency = Option(rs.getObject("frequency")).map(_ => rs.getDouble("frequency"))
          (rs.getInt("ord"), rs.getString("term"), frequency, rs.getDouble("total"))
        }
    val excluded = found.collect { case (ord, term, _, _) if ord > terms.wanted.size => term }.distinct
    val wanted   = found.filter(_._1 <= terms.wanted.size).distinctBy(_._2).take(MaxTerms)

    val counted: Seq[(String, Double, Double)] =
      if (wanted.forall(_._3.isDefined))
        wanted.map { case (_, term, frequency, total) =>
          (term, frequency.getOrElse(0.0) * total.max(1), total.max(1))
        }
      else {
        onSample()
        sample(conn, target, wanted.map(_._2))
      }

    val weighed = counted.map { case (term, documents, total) =>
      Weighed(term, documents, math.log(1 + (total - documents + 0.5) / (documents + 0.5)))
    }
    (weighed.sortBy(_.documents), excluded)
  }

  /** Each `tsquery` with the documents that match it among the table's first [[SampleRows]], and how many were read. */
  private def sample(conn: Connection, target: Target, queries: Seq[String]): Seq[(String, Double, Double)] = {
    val sql =
      s"""WITH sampled AS MATERIALIZED (
         |  SELECT ${target.tsVector} AS tsv FROM ${target.table} LIMIT $SampleRows
         |)
         |SELECT t.term, (SELECT count(*) FROM sampled WHERE tsv @@ t.term::tsquery) AS documents,
         |  (SELECT count(*) FROM sampled) AS total
         |FROM unnest(?::text[]) WITH ORDINALITY AS t(term, ord)
         |ORDER BY t.ord""".stripMargin
    rows(conn, sql, queries)(rs => (rs.getString("term"), rs.getDouble("documents"), rs.getDouble("total")))
  }

  /** Whether the table has been analysed and `pg_stats` leaves its statistics out for this role. */
  private def hidden(conn: Connection, target: Target): Boolean = {
    // the two conditions by which the view pg_stats hides a row
    val sql =
      s"""SELECT coalesce(pg_stat_get_last_analyze_time(t.oid), pg_stat_get_last_autoanalyze_time(t.oid)) IS NOT NULL
         |  AND (NOT has_any_column_privilege(s.oid, 'SELECT') OR row_security_active(s.oid)) AS hidden
         |FROM pg_class t, pg_class s
         |WHERE t.oid = to_regclass('${target.table}') AND s.oid = to_regclass('${target.statistics._1}')""".stripMargin
    Using.resource(conn.prepareStatement(sql))(stmt => collect(stmt)(_.getBoolean("hidden")).contains(true))
  }

  private def rows[A](conn: Connection, sql: String, texts: Seq[String])(read: ResultSet => A): Seq[A] =
    Using.resource(conn.prepareStatement(sql)) { stmt =>
      stmt.setArray(1, conn.createArrayOf("text", texts.toArray[AnyRef]))
      collect(stmt)(read)
    }

  private def collect[A](stmt: PreparedStatement)(read: ResultSet => A): Seq[A] =
    Using.resource(stmt.executeQuery()) { rs =>
      val found = ArrayBuffer.empty[A]
      while (rs.next()) found += read(rs)
      found.toSeq
    }

  /**
   * Ranks the documents that match a `tsquery`, with the average length given or, if none is, measured over them;
   * returns the average used, `None` when nothing matched.
   */
  private def rank(
    conn: Connection,
    target: Target,
    terms: Seq[Weighed],
    required: Int,
    topK: Int,
    candidates: Int,
    lengthNormalization: Double,
    condition: Condition,
    snippetWords: Option[Int]
  )(matching: String, averageLength: Option[Double]): (Seq[KeywordSearchResult], Option[Double]) = {
    val each = terms.indices
    val held =
      if (required <= 1) "" else each.map(_ => "(tsv @@ ?::tsquery)::int").mkString("WHERE ", " + ", " >= ?")
    val highlight = snippetWords.fold("") { words =>
      s""", ts_headline('${target.language}', content, ?::tsquery,
         |    'StartSel=<b>, StopSel=</b>, MaxFragments=3, MaxWords=$words, MinWords=5, FragmentDelimiter=...') AS highlight""".stripMargin
    }
    // `|| ''` reads a stored tsvector once: a long one is compressed, and each term would decompress it again. OFFSET 0
    // and LIMIT keep the planner from merging the steps, which would compute an expression once per use.
    val sql =
      s"""WITH matched AS (
         |  SELECT id, content, metadata, (${target.tsVector}) || ''::tsvector AS tsv
         |  FROM ${target.table}
         |  WHERE ${target.tsVector} @@ ?::tsquery AND ${condition.sql}
         |  OFFSET 0
         |), candidates AS (
         |  SELECT * FROM matched $held LIMIT ?
         |), measured AS (
         |  SELECT *, coalesce(?::float8, avg(length(tsv)) OVER ()) AS average FROM candidates
         |), counted AS (
         |  SELECT id, content, metadata, average,
         |    ${each.map(i => s"ts_rank_cd('{1,1,1,1}', tsv, ?::tsquery) AS tf$i").mkString(", ")},
         |    $K1 * (1 - ?::float8 + ?::float8 * length(tsv) / average) AS norm
         |  FROM measured OFFSET 0
         |), best AS (
         |  SELECT id, content, metadata, average,
         |    ${each.map(i => s"?::float8 * tf$i / (tf$i + norm)").mkString(" + ")} AS score
         |  FROM counted ORDER BY score DESC, id LIMIT ?
         |)
         |SELECT id, content, metadata, average, score$highlight
         |FROM best ORDER BY score DESC, id""".stripMargin

    Using.resource(conn.prepareStatement(sql)) { stmt =>
      stmt.setString(1, matching)
      var next                        = condition.bind(conn, stmt, 2)
      def string(value: String): Unit = { stmt.setString(next, value); next += 1 }
      def int(value: Int): Unit       = { stmt.setInt(next, value); next += 1 }
      def double(value: Double): Unit = { stmt.setDouble(next, value); next += 1 }

      if (required > 1) {
        terms.foreach(t => string(t.tsQuery))
        int(required)
      }
      int(candidates)
      averageLength.fold { stmt.setNull(next, Types.DOUBLE); next += 1 }(double)
      terms.foreach(t => string(t.tsQuery))
      double(lengthNormalization)
      double(lengthNormalization)
      terms.foreach(t => double(t.weight))
      int(topK)
      if (snippetWords.isDefined) string(or(terms.map(_.tsQuery)))

      val found = collect(stmt) { rs =>
        val result = KeywordSearchResult(
          id = rs.getString("id"),
          content = Option(rs.getString("content")).getOrElse(""),
          score = rs.getDouble("score"),
          metadata = PgMetadataJson.read(rs.getString("metadata")),
          highlights =
            if (snippetWords.isDefined) Option(rs.getString("highlight")).filter(_.nonEmpty).toSeq else Seq.empty
        )
        (result, rs.getDouble("average"))
      }
      (found.map(_._1), found.headOption.map(_._2))
    }
  }
}
