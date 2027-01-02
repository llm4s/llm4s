package org.llm4s.vectorstore

import org.llm4s.types.Result
import org.llm4s.util.PrivateSqliteFile
import org.llm4s.error.ProcessingError

import java.sql.{ Connection, DriverManager, ResultSet }
import scala.util.{ Try, Using }
import upickle.default._

/**
 * SQLite FTS5-based keyword index implementation.
 *
 * Uses SQLite's Full-Text Search 5 extension with BM25 scoring.
 * FTS5 provides efficient text indexing and ranking capabilities.
 *
 * Features:
 * - BM25 relevance scoring
 * - Snippet highlighting
 * - Phrase matching with balanced double quotes
 * - Prefix matching with a trailing *
 *
 * A query is free text, never FTS5 syntax: every word is an optional term, so a document need not hold all of them
 * and BM25 ranks those holding more first. Operator words and symbols (`NOT`, `NEAR`, `:`, `^`, `-`, parentheses) are
 * searched as text, and a blank query answers with nothing.
 * - "hello world" - documents containing either term, those with both first
 * - "\"hello world\"" - exact phrase match
 * - "hello*" - prefix match
 *
 * Re-indexing an id replaces its document in the full-text index too, and an index written before that was so is
 * rebuilt when it is opened.
 *
 * The [[SQLiteKeywordIndex.Tokenizer]] is fixed when the index is created, and opening it with another is a `Left`.
 * The default, `Unicode61`, splits words at spaces and punctuation, so a run of Chinese or Japanese text is one token
 * and a word inside it is never found; `Trigram` finds any substring of three or more characters, in any script.
 */
final class SQLiteKeywordIndex private (
  private val connection: Connection,
  val tableName: String,
  val tokenizer: SQLiteKeywordIndex.Tokenizer,
  // whether the index lives only in this process's memory, so `RAG` can warn beside a durable vector store (#4419)
  private[llm4s] val isInMemory: Boolean
) extends KeywordIndex {

  private val ftsTableName = s"${tableName}_fts"

  // Initialize tables
  initializeTables()

  private def initializeTables(): Unit = {
    val stmt = connection.createStatement()

    // Main table for document storage and metadata
    stmt.executeUpdate(s"""
      CREATE TABLE IF NOT EXISTS $tableName (
        id TEXT PRIMARY KEY,
        content TEXT NOT NULL,
        metadata TEXT
      )
    """)

    // FTS5 virtual table for full-text search
    // Standard FTS5 table that stores its own content for snippet() support
    stmt.executeUpdate(s"""
      CREATE VIRTUAL TABLE IF NOT EXISTS $ftsTableName USING fts5(
        id,
        content${tokenizer.option}
      )
    """)

    // Triggers to keep FTS index in sync with main table
    stmt.executeUpdate(s"""
      CREATE TRIGGER IF NOT EXISTS ${tableName}_ai AFTER INSERT ON $tableName BEGIN
        INSERT INTO $ftsTableName(id, content) VALUES (NEW.id, NEW.content);
      END
    """)

    stmt.executeUpdate(s"""
      CREATE TRIGGER IF NOT EXISTS ${tableName}_ad AFTER DELETE ON $tableName BEGIN
        DELETE FROM $ftsTableName WHERE id = OLD.id;
      END
    """)

    stmt.executeUpdate(s"""
      CREATE TRIGGER IF NOT EXISTS ${tableName}_au AFTER UPDATE ON $tableName BEGIN
        DELETE FROM $ftsTableName WHERE id = OLD.id;
        INSERT INTO $ftsTableName(id, content) VALUES (NEW.id, NEW.content);
      END
    """)

    // An index written before #2994 may hold an FTS row per earlier version of a re-indexed document: rebuild the FTS
    // table from the documents when the two disagree. Idempotent, and a no-op on a consistent index. The check and the
    // rebuild run in one write transaction, its lock taken before the check (BEGIN IMMEDIATE): a write from another
    // connection between them would otherwise be indexed twice, once by its trigger and once by the rebuild.
    stmt.execute("BEGIN IMMEDIATE")
    val outcome = Try {
      val counts = stmt.executeQuery(s"SELECT (SELECT COUNT(*) FROM $ftsTableName), (SELECT COUNT(*) FROM $tableName)")
      val stale  = counts.next() && counts.getLong(1) != counts.getLong(2)
      counts.close()
      if (stale) {
        stmt.executeUpdate(s"DELETE FROM $ftsTableName")
        stmt.executeUpdate(s"INSERT INTO $ftsTableName(id, content) SELECT id, content FROM $tableName")
      }
    }.flatMap(_ => Try(stmt.execute("COMMIT")).map(_ => ()))
    outcome.failed.foreach(_ => Try(stmt.execute("ROLLBACK")))
    stmt.close()
    outcome.get
  }

  override def index(doc: KeywordDocument): Result[Unit] = locked {
    indexBatch(Seq(doc))
  }

  override def indexBatch(docs: Seq[KeywordDocument]): Result[Unit] = locked {
    if (docs.isEmpty) Right(())
    else
      withTransaction {
        // An upsert, not INSERT OR REPLACE: REPLACE deletes the old row without firing the delete trigger (unless
        // recursive_triggers is on), which left the old text in the FTS table, still searchable (#2994). DO UPDATE
        // fires the update trigger, which replaces the FTS row.
        val sql =
          s"""INSERT INTO $tableName (id, content, metadata) VALUES (?, ?, ?)
             |ON CONFLICT(id) DO UPDATE SET content = excluded.content, metadata = excluded.metadata""".stripMargin
        val stmt = connection.prepareStatement(sql)

        docs.foreach { doc =>
          stmt.setString(1, doc.id)
          stmt.setString(2, doc.content)
          stmt.setString(3, serializeMetadata(doc.metadata))
          stmt.addBatch()
        }

        stmt.executeBatch()
        stmt.close()
      }
  }

  override def search(
    query: String,
    topK: Int,
    filter: Option[MetadataFilter]
  ): Result[Seq[KeywordSearchResult]] = locked {
    // bm25() returns negative values (more negative = more relevant), so it is negated
    runSearch(query, topK, filter, s"-bm25($ftsTableName) as score", includeHighlights = false, "Search failed")
  }

  /**
   * Runs one FTS5 match: `query` made a safe match expression ([[SQLiteKeywordIndex.matchExpression]]), the filter
   * bound as parameters. A query with no searchable term answers with nothing, as `PgKeywordIndex` does.
   */
  private def runSearch(
    query: String,
    topK: Int,
    filter: Option[MetadataFilter],
    columns: String,
    includeHighlights: Boolean,
    failure: String
  ): Result[Seq[KeywordSearchResult]] = locked {
    SQLiteKeywordIndex.matchExpression(query) match {
      // SQLite reads `LIMIT -1` as no limit, so a `topK` of zero or less must not reach it (#4098)
      case _ if topK <= 0 => Right(Seq.empty)
      case None           => Right(Seq.empty)
      case Some(expression) =>
        Try {
          val (filterSql, filterParams) = filter.fold(("1=1", Seq.empty[String]))(filterToSql)
          val sql =
            s"""
            SELECT d.id, d.content, d.metadata, $columns
            FROM $ftsTableName f
            JOIN $tableName d ON f.id = d.id
            WHERE f.content MATCH ? AND $filterSql
            ORDER BY score DESC
            LIMIT ?
          """
          val stmt = connection.prepareStatement(sql)
          stmt.setString(1, expression)
          filterParams.zipWithIndex.foreach { case (p, i) => stmt.setString(i + 2, p) }
          stmt.setInt(filterParams.size + 2, topK)
          val rs      = stmt.executeQuery()
          val results = collectResults(rs, includeHighlights)
          stmt.close()
          results
        }.toEither.left.map(e => ProcessingError("keyword-index", s"$failure: ${e.getMessage}"))
    }
  }

  override def searchWithHighlights(
    query: String,
    topK: Int,
    snippetLength: Int,
    filter: Option[MetadataFilter]
  ): Result[Seq[KeywordSearchResult]] = locked {
    runSearch(
      query,
      topK,
      filter,
      s"-bm25($ftsTableName) as score, snippet($ftsTableName, 1, '<b>', '</b>', '...', $snippetLength) as highlight",
      includeHighlights = true,
      "Search with highlights failed"
    )
  }

  override def get(id: String): Result[Option[KeywordDocument]] = locked {
    Try {
      val sql  = s"SELECT id, content, metadata FROM $tableName WHERE id = ?"
      val stmt = connection.prepareStatement(sql)
      stmt.setString(1, id)

      val rs = stmt.executeQuery()
      val result =
        if (rs.next()) {
          Some(
            KeywordDocument(
              id = rs.getString("id"),
              content = rs.getString("content"),
              metadata = deserializeMetadata(rs.getString("metadata"))
            )
          )
        } else None

      stmt.close()
      result
    }.toEither.left.map(e => ProcessingError("keyword-index", s"Get failed: ${e.getMessage}"))
  }

  override def delete(id: String): Result[Unit] = locked {
    deleteBatch(Seq(id))
  }

  override def deleteBatch(ids: Seq[String]): Result[Unit] = locked {
    if (ids.isEmpty) Right(())
    else
      withTransaction {
        // in chunks below SQLite's bound-variable limit (#3007)
        ids.grouped(SQLiteVectorStore.MaxIdsPerStatement).foreach { chunk =>
          val placeholders = chunk.map(_ => "?").mkString(",")
          Using.resource(connection.prepareStatement(s"DELETE FROM $tableName WHERE id IN ($placeholders)")) { stmt =>
            chunk.zipWithIndex.foreach { case (id, i) => stmt.setString(i + 1, id) }
            stmt.executeUpdate()
          }
        }
      }
  }

  override def deleteByPrefix(prefix: String): Result[Long] = locked {
    Try {
      val stmt = connection.prepareStatement(s"DELETE FROM $tableName WHERE id GLOB ?")
      stmt.setString(1, SqlLikePattern.globPrefix(prefix))
      val deleted = stmt.executeUpdate().toLong
      stmt.close()
      deleted
    }.toEither.left.map(e => ProcessingError("keyword-index", s"Delete by prefix failed: ${e.getMessage}"))
  }

  override def count(): Result[Long] = locked {
    Try {
      val stmt = connection.createStatement()
      val rs   = stmt.executeQuery(s"SELECT COUNT(*) FROM $tableName")
      rs.next()
      val count = rs.getLong(1)
      stmt.close()
      count
    }.toEither.left.map(e => ProcessingError("keyword-index", s"Count failed: ${e.getMessage}"))
  }

  override def clear(): Result[Unit] = locked {
    withTransaction {
      val stmt = connection.createStatement()
      stmt.executeUpdate(s"DELETE FROM $tableName")
      stmt.close()
    }
  }

  override def close(): Unit = locked {
    if (!connection.isClosed) {
      connection.close()
    }
  }

  override def stats(): Result[KeywordIndexStats] = locked {
    Try {
      val stmt = connection.createStatement()

      // Get document count
      val countRs = stmt.executeQuery(s"SELECT COUNT(*) FROM $tableName")
      countRs.next()
      val totalDocs = countRs.getLong(1)

      // Approximate total tokens (word count)
      val tokensRs = stmt.executeQuery(
        s"SELECT SUM(LENGTH(content) - LENGTH(REPLACE(content, ' ', '')) + 1) FROM $tableName"
      )
      tokensRs.next()
      val totalTokens = Option(tokensRs.getLong(1)).filter(_ > 0)

      // Average document length
      val avgLength = totalTokens.map(_.toDouble / totalDocs.max(1))

      stmt.close()

      KeywordIndexStats(
        totalDocuments = totalDocs,
        totalTokens = totalTokens,
        avgDocumentLength = avgLength
      )
    }.toEither.left.map(e => ProcessingError("keyword-index", s"Stats failed: ${e.getMessage}"))
  }

  // Helper methods

  /**
   * Runs `f` in one transaction on the index's one connection, with the lock held so no other operation joins it
   * (#3007): commit and rollback inside the `Try`, and autocommit restored whatever happens, so a later write is never
   * left uncommitted.
   */
  private def withTransaction[T](f: => T): Result[Unit] = connection.synchronized {
    val outcome = Try(connection.setAutoCommit(false))
      .flatMap(_ => Try(f))
      .flatMap(_ => Try(connection.commit()))
      .recoverWith { case failure =>
        Try(connection.rollback())
        scala.util.Failure(failure)
      }
    Try(connection.setAutoCommit(true))
    outcome.toEither.left.map(e => ProcessingError("keyword-index", s"Transaction failed: ${e.getMessage}"))
  }

  /** Runs `block` alone on the index's one connection: operations from several threads never interleave (#3007). */
  private def locked[A](block: => A): A = connection.synchronized(block)

  private def collectResults(rs: ResultSet, includeHighlights: Boolean): Seq[KeywordSearchResult] = {
    val builder = Seq.newBuilder[KeywordSearchResult]
    while (rs.next()) {
      val highlights =
        if (includeHighlights) Seq(rs.getString("highlight"))
        else Seq.empty

      builder += KeywordSearchResult(
        id = rs.getString("id"),
        content = rs.getString("content"),
        score = rs.getDouble("score"),
        metadata = deserializeMetadata(rs.getString("metadata")),
        highlights = highlights
      )
    }
    builder.result()
  }

  /**
   * Whether the metadata has an entry with the bound key that meets `condition`: `SQLiteVectorStore`'s form, so a
   * filter selects the same documents in both legs of a hybrid search. The key is a bound value, not a JSON path, so
   * a key holding `.`, a space, `:` or `/` names itself (#2995).
   */
  private def metadataEntry(condition: String): String =
    "EXISTS (SELECT 1 FROM json_each(CASE WHEN json_valid(d.metadata) THEN d.metadata ELSE '{}' END) " +
      s"WHERE key = ? AND type = 'text' AND $condition)"

  // balanced first: a long chain of And or Or is rendered as a tree of logarithmic depth, never overflowing the stack (#4682)
  private def filterToSql(filter: MetadataFilter): (String, Seq[String]) = renderFilter(MetadataFilter.balanced(filter))

  private def renderFilter(filter: MetadataFilter): (String, Seq[String]) = filter match {
    case MetadataFilter.All                => ("1=1", Seq.empty)
    case MetadataFilter.Equals(key, value) => (metadataEntry("value = ?"), Seq(key, value))
    // instr is a literal, case-sensitive substring test: LIKE would read % and _ as wildcards and fold ASCII case
    case MetadataFilter.Contains(key, substring)        => (metadataEntry("instr(value, ?) > 0"), Seq(key, substring))
    case MetadataFilter.HasKey(key)                     => (metadataEntry("1=1"), Seq(key))
    case MetadataFilter.In(_, values) if values.isEmpty => ("1=0", Seq.empty)
    case MetadataFilter.In(key, values) =>
      (metadataEntry(s"value IN (${Seq.fill(values.size)("?").mkString(",")})"), Seq(key) ++ values.toSeq)
    case MetadataFilter.Gt(key, bound)  => range(key, ">", bound)
    case MetadataFilter.Gte(key, bound) => range(key, ">=", bound)
    case MetadataFilter.Lt(key, bound)  => range(key, "<", bound)
    case MetadataFilter.Lte(key, bound) => range(key, "<=", bound)
    case MetadataFilter.CompareTime(key, op, value) =>
      val (operator, millis) = TimeMetadata.bound(op, value)
      (metadataEntry(TimeMetadata.sqlite(operator)), Seq(key, millis.toString))
    case MetadataFilter.CompareInteger(key, op, value) =>
      (metadataEntry(IntegerMetadata.sqlite(op)), Seq(key, value.toString))
    case MetadataFilter.ContainsAny(_, values) if values.isEmpty => ("1=0", Seq.empty)
    case MetadataFilter.ContainsAny(key, values) =>
      (metadataEntry(ListMetadata.sqliteAny(values.size)), Seq(key) ++ values.toSeq)
    case MetadataFilter.ContainsAll(key, values) =>
      (metadataEntry(ListMetadata.sqliteAll(values.size)), Seq(key) ++ values.toSeq)
    case MetadataFilter.And(left, right) =>
      val (l, lp) = renderFilter(left)
      val (r, rp) = renderFilter(right)
      (s"($l AND $r)", lp ++ rp)
    case MetadataFilter.Or(left, right) =>
      val (l, lp) = renderFilter(left)
      val (r, rp) = renderFilter(right)
      (s"($l OR $r)", lp ++ rp)
    case MetadataFilter.Not(inner) =>
      val (i, ip) = renderFilter(inner)
      (s"NOT ($i)", ip)
  }

  /** A range filter: the entry's text is a number (`NumericMetadata`) that compares as asked. An unusable bound selects nothing. */
  private def range(key: String, op: String, bound: Double): (String, Seq[String]) =
    if (NumericMetadata.usable(bound))
      (metadataEntry(NumericMetadata.sqlite(op)), Seq(key, NumericMetadata.text(bound)))
    else ("1=0", Seq.empty)

  private def serializeMetadata(metadata: Map[String, String]): String =
    if (metadata.isEmpty) "{}"
    else write(metadata)

  private def deserializeMetadata(json: String): Map[String, String] =
    if (json == null || json.isEmpty || json == "{}") Map.empty
    else
      Try(read[Map[String, String]](json)).getOrElse(Map.empty)
}

object SQLiteKeywordIndex {

  /**
   * The FTS5 tokenizer an index splits text with (#3026), fixed when the index is created.
   *
   *  - `Unicode61`, the default: words split at spaces and punctuation, case and diacritics folded. A run of
   *    unsegmented text (Chinese, Japanese, Thai) is one token, so a word inside it is not found.
   *  - `Trigram`: every three-character substring is a token, so a query of three or more characters finds any text
   *    that contains it, in any script. A query word shorter than three characters matches nothing, and there is no
   *    stemming. The index is about three times the size of the text.
   */
  enum Tokenizer(private[vectorstore] val fts5Name: String) {
    case Unicode61 extends Tokenizer("unicode61")
    case Trigram   extends Tokenizer("trigram")

    /** The `tokenize` option of the FTS5 table; none for `Unicode61`, FTS5's default, as indexes were always made. */
    private[vectorstore] def option: String = this match {
      case Unicode61 => ""
      case Trigram   => ", tokenize = 'trigram'"
    }
  }

  private val TokenizeOption = """(?i)tokenize\s*=\s*['"]?\s*([A-Za-z0-9_]+)""".r.unanchored

  /** The tokenizer named in an FTS5 table's `CREATE VIRTUAL TABLE`: FTS5's default, `unicode61`, when none is. */
  private[vectorstore] def tokenizerName(createSql: String): String =
    createSql match {
      case TokenizeOption(name) => name.toLowerCase(java.util.Locale.ROOT)
      case _                    => Tokenizer.Unicode61.fts5Name
    }

  /** A `Left` when the FTS5 table of `tableName` exists with a tokenizer other than `tokenizer`. */
  private def checkTokenizer(connection: Connection, tableName: String, tokenizer: Tokenizer): Result[Unit] =
    Try {
      // SQLite resolves table names ignoring ASCII case, so `DOCUMENTS` opens the table `documents` made
      Using.resource(
        connection.prepareStatement("SELECT sql FROM sqlite_master WHERE type = 'table' AND name = ? COLLATE NOCASE")
      ) { stmt =>
        stmt.setString(1, s"${tableName}_fts")
        Using.resource(stmt.executeQuery())(rs => if (rs.next()) Option(rs.getString(1)) else None)
      }
    }.toEither.left
      .map(e => ProcessingError("keyword-index", s"Failed to read the index's tokenizer: ${e.getMessage}"))
      .flatMap {
        case Some(sql) if tokenizerName(sql) != tokenizer.fts5Name =>
          Left(
            ProcessingError(
              "keyword-index",
              s"The keyword index $tableName was created with the ${tokenizerName(sql)} tokenizer, not " +
                s"${tokenizer.fts5Name}: open it with that tokenizer, or index the documents again into a new table"
            )
          )
        case _ => Right(())
      }

  /** An index over `connection`, which is closed when the index cannot be opened: a leaked one keeps the file locked. */
  private def open(
    connection: Connection,
    tableName: String,
    tokenizer: Tokenizer,
    inMemory: Boolean
  ): Result[SQLiteKeywordIndex] = {
    val opened = checkTokenizer(connection, tableName, tokenizer).flatMap { _ =>
      Try(new SQLiteKeywordIndex(connection, tableName, tokenizer, inMemory)).toEither.left
        .map(e => ProcessingError("keyword-index", s"Failed to create index: ${e.getMessage}"))
    }
    opened.left.foreach(_ => Try(connection.close()))
    opened
  }

  /**
   * The FTS5 match expression for a free-text query, or `None` when it holds no searchable term (#2995).
   *
   *  - A balanced `"..."` is a phrase; an unpaired `"` is text.
   *  - Every other word is a term; a word ending in `*` is a prefix term.
   *  - Each term is quoted, with `"` doubled, so nothing in it is read as FTS5 syntax: `AND`, `NOT`, `NEAR`, `:`,
   *    `^`, `+`, `-` and parentheses are searched as text. A bare upper-case `AND` or `OR` is a connector and dropped.
   *  - Terms are joined with `OR`: a document need not hold every word, and BM25 ranks those holding more first.
   */
  private[vectorstore] def matchExpression(query: String): Option[String] = {
    def searchable(s: String): Boolean = s.exists(Character.isLetterOrDigit)
    def quote(s: String): String       = "\"" + s.replace("\"", "\"\"") + "\""

    val text     = Option(query).getOrElse("")
    val segments = text.split("\"", -1).toVector
    // n quotes make n + 1 segments; with an odd n the last quote is unpaired, so its two sides are one text segment
    val paired =
      if (segments.size % 2 == 0) segments.dropRight(2) :+ (segments(segments.size - 2) + " " + segments.last)
      else segments

    val terms = paired.zipWithIndex.flatMap {
      case (phrase, i) if i % 2 == 1 =>
        val trimmed = phrase.trim.replaceAll("\\s+", " ")
        if (searchable(trimmed)) Seq(quote(trimmed)) else Seq.empty
      case (words, _) =>
        words
          .split("\\s+")
          .toSeq
          .filterNot(w => w == "AND" || w == "OR")
          .flatMap { word =>
            val base = word.stripSuffix("*")
            if (!searchable(base)) Seq.empty
            else if (word.endsWith("*") && base.nonEmpty && !base.endsWith("*")) Seq(quote(base) + "*")
            else Seq(quote(word))
          }
    }
    if (terms.isEmpty) None else Some(terms.distinct.mkString(" OR "))
  }

  private val ValidSqliteTableNamePattern: String = "^[a-zA-Z_][a-zA-Z0-9_]*$"

  private def validateTableName(tableName: String): Result[String] = {
    val trimmed = Option(tableName).map(_.trim).getOrElse("")
    if (trimmed.isEmpty)
      Left(ProcessingError("keyword-index", "Table name must not be empty"))
    else if (!trimmed.matches(ValidSqliteTableNamePattern))
      Left(
        ProcessingError(
          "keyword-index",
          s"Invalid table name: '$tableName'. Must start with a letter or underscore and contain only letters, digits, or underscores."
        )
      )
    else
      Right(trimmed)
  }

  /**
   * Create a file-based keyword index.
   *
   * @param path Path to SQLite database file
   * @param tableName Table name for documents (default: "documents")
   * @param tokenizer How text is split into terms (default: `Unicode61`); fixed when the index is created
   * @return New keyword index
   */
  def apply(
    path: String,
    tableName: String = "documents",
    tokenizer: Tokenizer = Tokenizer.Unicode61
  ): Result[SQLiteKeywordIndex] =
    validateTableName(tableName).flatMap { validatedTableName =>
      Try {
        Class.forName("org.sqlite.JDBC")
        PrivateSqliteFile.prepare(path, SQLiteVectorStore.JdbcPragmas)
        DriverManager.getConnection(s"jdbc:sqlite:$path")
      }.toEither.left
        .map(e => ProcessingError("keyword-index", s"Failed to create index: ${e.getMessage}"))
        // a failed initialisation closes the connection: a leaked one keeps the file locked (#3007)
        .flatMap(connection => open(connection, validatedTableName, tokenizer, inMemory = false))
    }

  /**
   * Create an in-memory keyword index.
   *
   * @param tableName Table name for documents (default: "documents")
   * @param tokenizer How text is split into terms (default: `Unicode61`)
   * @return New keyword index
   */
  def inMemory(
    tableName: String = "documents",
    tokenizer: Tokenizer = Tokenizer.Unicode61
  ): Result[SQLiteKeywordIndex] =
    validateTableName(tableName).flatMap { validatedTableName =>
      Try {
        Class.forName("org.sqlite.JDBC")
        DriverManager.getConnection("jdbc:sqlite::memory:")
      }.toEither.left
        .map(e => ProcessingError("keyword-index", s"Failed to create in-memory index: ${e.getMessage}"))
        .flatMap(connection => open(connection, validatedTableName, tokenizer, inMemory = true))
    }

  /**
   * Configuration for SQLite keyword index.
   *
   * @param path Path to database file (None for in-memory)
   * @param tableName Table name for documents
   * @param tokenizer How text is split into terms, fixed when the index is created
   */
  final case class Config(
    path: Option[String] = None,
    tableName: String = "documents",
    tokenizer: Tokenizer = Tokenizer.Unicode61
  ) {
    def withPath(p: String): Config         = copy(path = Some(p))
    def inMemory: Config                    = copy(path = None)
    def withTableName(name: String): Config = copy(tableName = name)
    def withTokenizer(t: Tokenizer): Config = copy(tokenizer = t)
  }

  object Config {
    val default: Config            = Config()
    val inMemory: Config           = Config(path = None)
    def file(path: String): Config = Config(path = Some(path))
  }

  /**
   * Create a keyword index from configuration.
   *
   * @param config Index configuration
   * @return New keyword index
   */
  def apply(config: Config): Result[SQLiteKeywordIndex] =
    config.path match {
      case Some(path) => apply(path, config.tableName, config.tokenizer)
      case None       => inMemory(config.tableName, config.tokenizer)
    }
}
