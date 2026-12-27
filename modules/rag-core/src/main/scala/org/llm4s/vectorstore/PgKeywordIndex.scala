package org.llm4s.vectorstore

import org.llm4s.types.Result
import org.llm4s.error.{ LLMError, ProcessingError }
import org.llm4s.util.{ SqlIdentifier, Redaction }
import org.llm4s.security.Secret

import com.zaxxer.hikari.{ HikariConfig, HikariDataSource }
import org.slf4j.LoggerFactory
import java.sql.{ Connection, PreparedStatement, ResultSet, SQLException }
import java.util.concurrent.atomic.AtomicBoolean
import javax.sql.DataSource
import scala.collection.mutable.ArrayBuffer
import scala.util.{ Try, Using }

/**
 * PostgreSQL-based keyword index implementation using native full-text search.
 *
 * Uses PostgreSQL's tsvector/tsquery for efficient text indexing and ranking. A document must hold every word of
 * the query, unless [[PgKeywordSearchOptions]] ask for any or some of them (#4291): those holding more of the words,
 * and rarer ones, then rank first.
 *
 * Requirements:
 * - PostgreSQL 16+ (18+ recommended for best performance)
 *
 * Features:
 * - Native PostgreSQL full-text search with tsvector
 * - ts_rank_cd scoring; BM25-like when not every word must match, a word's rarity read from PostgreSQL's own
 *   statistics (kept by autovacuum, or `ANALYZE`)
 * - ts_headline for snippet highlighting
 * - GIN indexing for fast full-text lookups
 * - JSONB metadata storage with GIN index
 * - Connection pooling via HikariCP
 *
 * Query syntax:
 * - "hello world" - documents containing both terms, or either under [[KeywordMatch.AnyTerm]]
 * - "hello OR world" - documents containing either term
 * - "-hello" - exclude documents with hello
 * - "\"hello world\"" - exact phrase match
 *
 * The text search configuration (`language`) is fixed when the table is created: opening the table with another one
 * is a `Left`. PostgreSQL's parser makes a run of Chinese or Japanese text one word; a custom configuration such as
 * zhparser's segments it.
 *
 * @param dataSource JDBC connection pool: one the index created (HikariCP), or a caller-owned `javax.sql.DataSource`
 * @param tableName Base table name (creates {tableName}_keyword table, its name fitted to 63 bytes)
 * @param language PostgreSQL text search configuration (default: "english"), built-in or custom
 * @param ownsDataSource Whether to close dataSource on close()
 * @param searchOptions How a query matches and ranks documents
 */
final class PgKeywordIndex private (
  private val dataSource: DataSource,
  val tableName: String,
  val language: String,
  val ownsDataSource: Boolean,
  val searchOptions: PgKeywordSearchOptions
) extends KeywordIndex {

  private val statisticsWarning = new PgKeywordRanking.StatisticsWarning(LoggerFactory.getLogger(getClass))

  /** `<tableName>_keyword`, fitted to Postgres's 63-byte identifiers (#3374). */
  private[vectorstore] val keywordTableName: String = PgIdentifiers.derived("", tableName, "_keyword")

  /**
   * Creates the table and its indexes if they are missing, then checks that the table's `content_tsv` column was
   * generated with this index's `language` (#3026): a table created with `english` and opened with `german` would
   * keep English-stemmed terms while queries are parsed as German, and lose recall with no error.
   */
  private def initializeSchema(): Result[Unit] =
    Try(withConnection { conn =>
      for {
        requested <- configurationOid(conn)
        _ = renameLegacyTable(conn)
        _ = createTables(conn)
        _ <- checkStoredConfiguration(conn, requested)
      } yield ()
    }).toEither.left.map(PgKeywordIndex.createFailure).flatMap(identity)

  /** The oid of `language`'s text search configuration, or a `Left` naming it when the database has none. */
  private def configurationOid(conn: Connection): Result[Long] =
    Try {
      Using.resource(conn.prepareStatement("SELECT CAST(? AS regconfig)::oid")) { stmt =>
        stmt.setString(1, language)
        Using.resource(stmt.executeQuery())(rs => if (rs.next()) Some(rs.getLong(1)) else None)
      }
    }.toEither.left
      .map[LLMError] {
        case e: SQLException if e.getSQLState == "42704" =>
          ProcessingError(
            "pg-keyword-index",
            s"The database has no text search configuration '$language': create it, or install the extension that does"
          )
        case e => PgKeywordIndex.createFailure(e)
      }
      .flatMap(
        _.toRight(ProcessingError("pg-keyword-index", s"Could not resolve the text search configuration '$language'"))
      )

  /**
   * A table of a name too long for Postgres's identifiers was created as the first 63 bytes of `<table>_keyword`; it
   * is renamed to the fitted name, so its documents are still found (#3374).
   */
  private def renameLegacyTable(conn: Connection): Unit = {
    val legacy = PgIdentifiers.truncated(s"${tableName}_keyword")
    if (legacy != keywordTableName && !legacy.equalsIgnoreCase(tableName)) {
      val sql =
        """SELECT to_regclass(?) IS NULL AND EXISTS (
          |  SELECT 1 FROM pg_attribute WHERE attrelid = to_regclass(?) AND attname = 'content_tsv' AND NOT attisdropped
          |)""".stripMargin
      val rename = Using.resource(conn.prepareStatement(sql)) { stmt =>
        stmt.setString(1, keywordTableName)
        stmt.setString(2, legacy)
        Using.resource(stmt.executeQuery())(rs => rs.next() && rs.getBoolean(1))
      }
      if (rename)
        Using.resource(conn.createStatement()) { stmt =>
          stmt.execute(s"ALTER TABLE IF EXISTS $legacy RENAME TO $keywordTableName")
          ()
        }
    }
  }

  private def createTables(conn: Connection): Unit =
    Using.resource(conn.createStatement()) { stmt =>
      // Main keyword table with generated tsvector column; `language` is a validated identifier
      stmt.execute(s"""
        CREATE TABLE IF NOT EXISTS $keywordTableName (
          id TEXT PRIMARY KEY,
          content TEXT NOT NULL,
          content_tsv TSVECTOR GENERATED ALWAYS AS (to_tsvector('$language', content)) STORED,
          metadata JSONB DEFAULT '{}',
          created_at TIMESTAMPTZ DEFAULT NOW()
        )
      """)

      // GIN index for fast full-text search
      stmt.execute(
        s"CREATE INDEX IF NOT EXISTS ${PgIdentifiers.index(keywordTableName, "_tsv")} ON $keywordTableName USING GIN(content_tsv)"
      )

      // GIN index for JSONB metadata queries
      stmt.execute(
        s"CREATE INDEX IF NOT EXISTS ${PgIdentifiers.index(keywordTableName, "_metadata")} ON $keywordTableName USING GIN(metadata)"
      )

      // Index for created_at ordering
      stmt.execute(
        s"CREATE INDEX IF NOT EXISTS ${PgIdentifiers.index(keywordTableName, "_created")} ON $keywordTableName(created_at)"
      )
      ()
    }

  /**
   * The configuration the table's `content_tsv` was generated with, read from the dependency Postgres records on it,
   * against `requested`: a `Left` naming both when they differ.
   */
  private def checkStoredConfiguration(conn: Connection, requested: Long): Result[Unit] = {
    val sql =
      """SELECT p.refobjid::oid, p.refobjid::regconfig::text
        |FROM pg_attrdef d
        |JOIN pg_attribute a ON a.attrelid = d.adrelid AND a.attnum = d.adnum
        |JOIN pg_depend p ON p.classid = 'pg_attrdef'::regclass AND p.objid = d.oid
        |  AND p.refclassid = 'pg_ts_config'::regclass
        |WHERE d.adrelid = to_regclass(?) AND a.attname = 'content_tsv'""".stripMargin
    val stored = Using.resource(conn.prepareStatement(sql)) { stmt =>
      stmt.setString(1, keywordTableName)
      Using.resource(stmt.executeQuery()) { rs =>
        val found = ArrayBuffer.empty[(Long, String)]
        while (rs.next()) found += (rs.getLong(1) -> rs.getString(2))
        found.toSeq
      }
    }
    stored.find(_._1 != requested) match {
      case Some((_, name)) =>
        Left(
          ProcessingError(
            "pg-keyword-index",
            s"The keyword table $keywordTableName was created with the text search configuration '$name', not " +
              s"'$language': open it with language \"$name\", or drop the table and index the documents again to " +
              "change it"
          )
        )
      case None => Right(())
    }
  }

  override def index(doc: KeywordDocument): Result[Unit] =
    indexBatch(Seq(doc))

  override def indexBatch(docs: Seq[KeywordDocument]): Result[Unit] =
    if (docs.isEmpty) Right(())
    else
      Try {
        withConnection { conn =>
          conn.setAutoCommit(false)
          val result = Try {
            val sql = s"""
              INSERT INTO $keywordTableName (id, content, metadata)
              VALUES (?, ?, ?::jsonb)
              ON CONFLICT (id) DO UPDATE SET
                content = EXCLUDED.content,
                metadata = EXCLUDED.metadata,
                created_at = NOW()
            """

            Using.resource(conn.prepareStatement(sql)) { stmt =>
              docs.foreach { doc =>
                stmt.setString(1, doc.id)
                stmt.setString(2, doc.content)
                stmt.setString(3, PgMetadataJson.write(doc.metadata))
                stmt.addBatch()
              }
              stmt.executeBatch()
            }
          }

          result match {
            case scala.util.Success(_) =>
              conn.commit()
              conn.setAutoCommit(true)
              Right(())
            case scala.util.Failure(e) =>
              conn.rollback()
              conn.setAutoCommit(true)
              Left(ProcessingError("pg-keyword-index", s"Index batch failed: ${PgErrors.message(e)}"))
          }
        }
      }.toEither.left
        .map[LLMError](e => ProcessingError("pg-keyword-index", s"Index batch failed: ${PgErrors.message(e)}"))
        .flatMap(identity)

  override def search(
    query: String,
    topK: Int,
    filter: Option[MetadataFilter]
  ): Result[Seq[KeywordSearchResult]] =
    find(query, topK, filter, snippetWords = None).toEither.left
      .map[LLMError](e => ProcessingError("pg-keyword-index", s"Search failed: ${Redaction.scrubKnown(e.getMessage)}"))
      .flatMap(identity)

  override def searchWithHighlights(
    query: String,
    topK: Int,
    snippetLength: Int,
    filter: Option[MetadataFilter]
  ): Result[Seq[KeywordSearchResult]] =
    // ts_headline's MaxWords, approximated from the snippet length
    find(query, topK, filter, snippetWords = Some(math.max(10, snippetLength / 5))).toEither.left
      .map[LLMError](e =>
        ProcessingError("pg-keyword-index", s"Search with highlights failed: ${Redaction.scrubKnown(e.getMessage)}")
      )
      .flatMap(identity)

  private def find(
    query: String,
    topK: Int,
    filter: Option[MetadataFilter],
    snippetWords: Option[Int]
  ): Try[Result[Seq[KeywordSearchResult]]] =
    Try {
      if (query.trim.isEmpty) Right(Seq.empty)
      else
        withFilter(filter) { (conn, filterClause, filterParams) =>
          val bind = (_: Connection, stmt: PreparedStatement, from: Int) => {
            filterParams.zipWithIndex.foreach { case (param, i) => setParameter(stmt, from + i, param) }
            from + filterParams.size
          }
          val ranked =
            if (searchOptions.matching == KeywordMatch.AllTerms) None
            else {
              val condition = PgKeywordRanking.Condition(filterClause, bind)
              PgKeywordRanking.search(
                conn,
                target,
                query,
                topK,
                searchOptions,
                condition,
                statisticsWarning,
                snippetWords
              )
            }
          ranked.getOrElse(websearch(conn, query, topK, filterClause, bind, snippetWords))
        }
    }

  private def target: PgKeywordRanking.Target =
    PgKeywordRanking.Target(keywordTableName, "content_tsv", (keywordTableName, Some("content_tsv")), language)

  /** Every term required, ranked with `ts_rank_cd`; and a query with no term to rank by, such as `-word`. */
  private def websearch(
    conn: Connection,
    query: String,
    topK: Int,
    filterClause: String,
    bind: (Connection, PreparedStatement, Int) => Int,
    snippetWords: Option[Int]
  ): Seq[KeywordSearchResult] = {
    val highlight = snippetWords.fold("") { words =>
      s""",
                 ts_headline('$language', content, query,
                   'StartSel=<b>, StopSel=</b>, MaxFragments=3, MaxWords=$words, MinWords=5, FragmentDelimiter=...') AS highlight"""
    }
    val sql = s"""
          SELECT id, content, metadata, ts_rank_cd(content_tsv, query) AS score$highlight
          FROM $keywordTableName, websearch_to_tsquery('$language', ?) AS query
          WHERE content_tsv @@ query AND $filterClause
          ORDER BY score DESC
          LIMIT ?
        """
    Using.resource(conn.prepareStatement(sql)) { stmt =>
      stmt.setString(1, query)
      stmt.setInt(bind(conn, stmt, 2), topK)
      Using.resource(stmt.executeQuery())(rs => collectResults(rs, includeHighlights = snippetWords.isDefined))
    }
  }

  override def get(id: String): Result[Option[KeywordDocument]] =
    Try {
      withConnection { conn =>
        Using.resource(conn.prepareStatement(s"SELECT id, content, metadata FROM $keywordTableName WHERE id = ?")) {
          stmt =>
            stmt.setString(1, id)
            Using.resource(stmt.executeQuery()) { rs =>
              if (rs.next()) {
                Some(
                  KeywordDocument(
                    id = rs.getString("id"),
                    content = rs.getString("content"),
                    metadata = PgMetadataJson.read(rs.getString("metadata"))
                  )
                )
              } else None
            }
        }
      }
    }.toEither.left.map(e => ProcessingError("pg-keyword-index", s"Get failed: ${Redaction.scrubKnown(e.getMessage)}"))

  override def delete(id: String): Result[Unit] =
    deleteBatch(Seq(id))

  override def deleteBatch(ids: Seq[String]): Result[Unit] =
    if (ids.isEmpty) Right(())
    else
      Try {
        withConnection { conn =>
          val placeholders = ids.map(_ => "?").mkString(",")
          Using.resource(conn.prepareStatement(s"DELETE FROM $keywordTableName WHERE id IN ($placeholders)")) { stmt =>
            ids.zipWithIndex.foreach { case (id, idx) =>
              stmt.setString(idx + 1, id)
            }
            stmt.executeUpdate()
            ()
          }
        }
      }.toEither.left.map(e =>
        ProcessingError("pg-keyword-index", s"Delete batch failed: ${Redaction.scrubKnown(e.getMessage)}")
      )

  override def deleteByPrefix(prefix: String): Result[Long] =
    Try {
      withConnection { conn =>
        Using.resource(
          conn.prepareStatement(s"DELETE FROM $keywordTableName WHERE id LIKE ? ${SqlLikePattern.EscapeClause}")
        ) { stmt =>
          stmt.setString(1, SqlLikePattern.prefix(prefix))
          stmt.executeUpdate().toLong
        }
      }
    }.toEither.left.map(e =>
      ProcessingError("pg-keyword-index", s"Delete by prefix failed: ${Redaction.scrubKnown(e.getMessage)}")
    )

  override def count(): Result[Long] =
    Try {
      withConnection { conn =>
        Using.resource(conn.createStatement()) { stmt =>
          Using.resource(stmt.executeQuery(s"SELECT COUNT(*) FROM $keywordTableName")) { rs =>
            rs.next()
            rs.getLong(1)
          }
        }
      }
    }.toEither.left.map(e =>
      ProcessingError("pg-keyword-index", s"Count failed: ${Redaction.scrubKnown(e.getMessage)}")
    )

  override def clear(): Result[Unit] =
    Try {
      withConnection { conn =>
        Using.resource(conn.createStatement()) { stmt =>
          stmt.execute(s"TRUNCATE TABLE $keywordTableName")
          ()
        }
      }
    }.toEither.left.map(e =>
      ProcessingError("pg-keyword-index", s"Clear failed: ${Redaction.scrubKnown(e.getMessage)}")
    )

  private val closed = new AtomicBoolean(false)

  /** Closes the connection pool only if this index owns it; a caller-owned `DataSource` is left open. */
  override def close(): Unit =
    if (ownsDataSource && closed.compareAndSet(false, true)) PgDataSources.closeOwned(dataSource)

  override def stats(): Result[KeywordIndexStats] =
    Try {
      withConnection { conn =>
        Using.resource(conn.createStatement()) { stmt =>
          // Document count
          val total = Using.resource(stmt.executeQuery(s"SELECT COUNT(*) FROM $keywordTableName")) { rs =>
            rs.next()
            rs.getLong(1)
          }

          // Approximate token count (word count)
          val totalTokens = Using.resource(
            stmt.executeQuery(
              s"SELECT SUM(array_length(regexp_split_to_array(content, '\\s+'), 1)) FROM $keywordTableName"
            )
          ) { rs =>
            rs.next()
            Option(rs.getLong(1)).filter(_ > 0)
          }

          // Average document length
          val avgLength = totalTokens.map(_.toDouble / total.max(1))

          // Table size
          val size = Try {
            Using.resource(stmt.executeQuery(s"SELECT pg_total_relation_size('$keywordTableName')")) { rs =>
              rs.next()
              Some(rs.getLong(1))
            }
          }.getOrElse(None)

          KeywordIndexStats(
            totalDocuments = total,
            totalTokens = totalTokens,
            avgDocumentLength = avgLength,
            indexSizeBytes = size
          )
        }
      }
    }.toEither.left.map(e =>
      ProcessingError("pg-keyword-index", s"Stats failed: ${Redaction.scrubKnown(e.getMessage)}")
    )

  // ============================================================
  // Helper Methods
  // ============================================================

  private def withConnection[A](f: Connection => A): A =
    Using.resource(dataSource.getConnection)(f)

  private def collectResults(rs: ResultSet, includeHighlights: Boolean): Seq[KeywordSearchResult] = {
    val builder = ArrayBuffer.empty[KeywordSearchResult]
    while (rs.next()) {
      val highlights =
        if (includeHighlights) {
          val highlight = rs.getString("highlight")
          if (highlight != null && highlight.nonEmpty) Seq(highlight)
          else Seq.empty
        } else Seq.empty

      builder += KeywordSearchResult(
        id = rs.getString("id"),
        content = rs.getString("content"),
        score = rs.getDouble("score"),
        metadata = PgMetadataJson.read(rs.getString("metadata")),
        highlights = highlights
      )
    }
    builder.toSeq
  }

  /** [[withConnection]], with `filter` as SQL this server can run; a filter it cannot run is refused. */
  private def withFilter[A](filter: Option[MetadataFilter])(
    f: (Connection, String, Seq[String]) => A
  ): Result[A] =
    withConnection { conn =>
      PgMetadataFilterSql.forServer(conn, filter).map { case (condition, params) => f(conn, condition, params) }
    }

  private def setParameter(stmt: PreparedStatement, index: Int, value: Any): Unit = value match {
    case s: String  => stmt.setString(index, s)
    case i: Int     => stmt.setInt(index, i)
    case l: Long    => stmt.setLong(index, l)
    case d: Double  => stmt.setDouble(index, d)
    case b: Boolean => stmt.setBoolean(index, b)
    case null       => stmt.setNull(index, java.sql.Types.NULL)
    case other      => stmt.setString(index, other.toString)
  }

}

object PgKeywordIndex {

  private val AllowedLanguages: Set[String] = Set(
    "simple",
    "english",
    "arabic",
    "armenian",
    "basque",
    "catalan",
    "danish",
    "dutch",
    "finnish",
    "french",
    "german",
    "greek",
    "hindi",
    "hungarian",
    "indonesian",
    "irish",
    "italian",
    "lithuanian",
    "nepali",
    "norwegian",
    "portuguese",
    "romanian",
    "russian",
    "serbian",
    "spanish",
    "swedish",
    "tamil",
    "turkish",
    "yiddish"
  )

  /**
   * A custom configuration's name: an unquoted identifier, optionally schema-qualified (`zhcfg`, `search.cjk`), each
   * part at most 63 characters. It is interpolated into SQL, so nothing else is accepted.
   */
  private val CustomConfiguration = "^[a-z_][a-z0-9_]{0,62}(\\.[a-z_][a-z0-9_]{0,62})?$"

  /**
   * `language` lower-cased: one of PostgreSQL's built-in text search configurations, or the name of a custom one
   * (#3026) - zhparser's, or any made with `CREATE TEXT SEARCH CONFIGURATION`. Whether a custom one exists is checked
   * against the database when the index opens.
   */
  private[vectorstore] def validateLanguage(language: String, operation: String): Result[String] =
    if (language == null)
      Left(ProcessingError(operation, "Language must not be null"))
    else {
      val normalized = language.trim.toLowerCase(java.util.Locale.ROOT)
      if (AllowedLanguages.contains(normalized) || normalized.matches(CustomConfiguration)) Right(normalized)
      else
        Left(
          ProcessingError(
            operation,
            s"Invalid language: '$language'. Use a built-in text search configuration " +
              s"(${AllowedLanguages.toSeq.sorted.mkString(", ")}) or the name of a custom one, an identifier of " +
              "letters, digits and underscores, optionally schema-qualified."
          )
        )
    }

  /**
   * Configuration for PgKeywordIndex.
   *
   * @param host Database host
   * @param port Database port
   * @param database Database name
   * @param user Database user
   * @param password Database password
   * @param tableName Base table name (creates {tableName}_keyword table)
   * @param maxPoolSize Maximum connection pool size (default: 10)
   * @param language PostgreSQL text search configuration (default: "english"): a built-in one, or a custom one's name
   * @param url The JDBC URL to connect to, when given whole ([[Config.fromJdbc]]): it is used as it is, and `host`,
   *            `port` and `database` are then only what could be read from it. `withHost`, `withPort` and
   *            `withDatabase` clear it.
   * @param searchOptions How a query matches and ranks documents
   */
  final case class Config(
    host: String = "localhost",
    port: Int = 5432,
    database: String = "postgres",
    user: String = "postgres",
    password: Secret = Secret(""),
    tableName: String = "documents",
    maxPoolSize: Int = 10,
    language: String = "english",
    url: Option[String] = None,
    searchOptions: PgKeywordSearchOptions = PgKeywordSearchOptions.default
  ) {
    def jdbcUrl: String = url.getOrElse(s"jdbc:postgresql://$host:$port/$database")

    def withTableName(name: String): Config           = copy(tableName = name)
    def withLanguage(lang: String): Config            = copy(language = lang)
    def withMaxPoolSize(size: Int): Config            = copy(maxPoolSize = size)
    def withHost(h: String): Config                   = copy(host = h, url = None)
    def withPort(p: Int): Config                      = copy(port = p, url = None)
    def withDatabase(db: String): Config              = copy(database = db, url = None)
    def withCredentials(u: String, p: Secret): Config = copy(user = u, password = p)
    def withJdbcUrl(jdbcUrl: String): Config          = copy(url = Some(jdbcUrl))

    def withSearchOptions(options: PgKeywordSearchOptions): Config = copy(searchOptions = options)
  }

  object Config {
    val default: Config = Config()

    def local(tableName: String = "documents"): Config =
      Config(tableName = tableName)

    private val SimpleUrl = """jdbc:postgresql://([^:/,\[\]]+)(?::(\d+))?/([^?]*).*""".r

    /**
     * A configuration that connects to `jdbcUrl` as it is (#3374), so every URL pgjdbc takes works: failover hosts
     * (`host1,host2`), IPv6 (`[::1]`), `jdbc:postgresql:///db`, and parameters such as `?sslmode=require`. `host`,
     * `port` and `database` are filled in when the URL is a plain `jdbc:postgresql://host[:port]/database`, and left
     * at their defaults otherwise; they are not what it connects to.
     */
    def fromJdbc(jdbcUrl: String, user: String, password: Secret, tableName: String = "documents"): Config = {
      JdbcUrlCredentials.register(jdbcUrl)
      val parsed = jdbcUrl match {
        case SimpleUrl(host, portStr, database) if database.nonEmpty =>
          Config(
            host = host,
            port = Option(portStr).flatMap(_.toIntOption).getOrElse(5432),
            database = database
          )
        case _ => Config()
      }
      parsed.copy(user = user, password = password, tableName = tableName, url = Some(jdbcUrl))
    }
  }

  /**
   * Create a PgKeywordIndex from configuration.
   *
   * @param config The index configuration
   * @return The keyword index or error
   */
  def apply(config: Config): Result[PgKeywordIndex] =
    SqlIdentifier.validate(config.tableName, "pg-keyword-index").flatMap { _ =>
      validateLanguage(config.language, "pg-keyword-index").flatMap { validatedLanguage =>
        Try {
          val hikariConfig = new HikariConfig()
          hikariConfig.setJdbcUrl(config.jdbcUrl)
          hikariConfig.setUsername(config.user)
          hikariConfig.setPassword(config.password.reveal)
          hikariConfig.setMaximumPoolSize(config.maxPoolSize)
          hikariConfig.setMinimumIdle(1)
          hikariConfig.setConnectionTimeout(HikariDefaults.ConnectionTimeout.toMillis)
          hikariConfig.setIdleTimeout(HikariDefaults.IdleTimeout.toMillis)
          hikariConfig.setMaxLifetime(HikariDefaults.MaxLifetime.toMillis)
          hikariConfig.addDataSourceProperty(PgErrors.DetailProperty, "false")
          new HikariDataSource(hikariConfig)
        }.toEither.left
          .map(createFailure)
          .flatMap { dataSource =>
            open(dataSource, config.tableName, validatedLanguage, ownsDataSource = true, config.searchOptions).left
              .map { e =>
                dataSource.close()
                e
              }
          }
      }
    }

  /** A new index over `dataSource`, its schema created and its language checked against the table's. */
  private def open(
    dataSource: DataSource,
    tableName: String,
    language: String,
    ownsDataSource: Boolean,
    searchOptions: PgKeywordSearchOptions
  ): Result[PgKeywordIndex] =
    searchOptions.validated("pg-keyword-index").flatMap { options =>
      Try(new PgKeywordIndex(dataSource, tableName, language, ownsDataSource, options)).toEither.left
        .map(createFailure)
        .flatMap(index => index.initializeSchema().map(_ => index))
    }

  private[vectorstore] def createFailure(e: Throwable): LLMError =
    ProcessingError("pg-keyword-index", s"Failed to create index: ${Redaction.scrubKnown(e.getMessage)}")

  /**
   * Create a PgKeywordIndex with an existing `javax.sql.DataSource`.
   *
   * Useful for sharing a connection pool with PgVectorStore, or the application's own pool (a doobie
   * `HikariTransactor`'s `kernel`, a Play or Slick pool, pgjdbc's `PGSimpleDataSource`).
   *
   * Note: The provided dataSource will NOT be closed when the index is closed.
   *
   * @param dataSource Existing `javax.sql.DataSource`, owned by the caller
   * @param tableName Base table name
   * @param language PostgreSQL text search configuration: a built-in one, or a custom one's name
   * @return The keyword index or error
   */
  def apply(dataSource: DataSource, tableName: String, language: String): Result[PgKeywordIndex] =
    apply(dataSource, tableName, language, PgKeywordSearchOptions.default)

  /**
   * Create a PgKeywordIndex with an existing `javax.sql.DataSource`, which is NOT closed when the index is closed.
   *
   * @param dataSource Existing `javax.sql.DataSource`, owned by the caller
   * @param tableName Base table name
   * @param language PostgreSQL text search configuration: a built-in one, or a custom one's name
   * @param searchOptions How a query matches and ranks documents
   * @return The keyword index or error
   */
  def apply(
    dataSource: DataSource,
    tableName: String,
    language: String,
    searchOptions: PgKeywordSearchOptions
  ): Result[PgKeywordIndex] =
    SqlIdentifier.validate(tableName, "pg-keyword-index").flatMap { _ =>
      validateLanguage(language, "pg-keyword-index").flatMap { validatedLanguage =>
        open(dataSource, tableName, validatedLanguage, ownsDataSource = false, searchOptions)
      }
    }

  /**
   * Create a PgKeywordIndex with an existing `javax.sql.DataSource` using default language.
   *
   * Note: The provided dataSource will NOT be closed when the index is closed.
   * The caller is responsible for managing the dataSource lifecycle.
   *
   * @param dataSource Existing `javax.sql.DataSource`, owned by the caller
   * @param tableName Base table name
   * @return The keyword index or error
   */
  def apply(dataSource: DataSource, tableName: String): Result[PgKeywordIndex] =
    apply(dataSource, tableName, "english")

  /**
   * Create a PgKeywordIndex from connection string.
   *
   * @param connectionString PostgreSQL connection string (jdbc:postgresql://...), used as it is
   * @param user Database user
   * @param password Database password
   * @param tableName Base table name
   * @return The keyword index or error
   */
  def apply(
    connectionString: String,
    user: String,
    password: Secret,
    tableName: String
  ): Result[PgKeywordIndex] =
    apply(Config.fromJdbc(connectionString, user, password, tableName))

  /**
   * Create a PgKeywordIndex with default local settings.
   *
   * Connects to localhost:5432/postgres with user postgres.
   *
   * @param tableName Base table name
   * @return The keyword index or error
   */
  def local(tableName: String = "documents"): Result[PgKeywordIndex] =
    apply(Config.local(tableName))
}
