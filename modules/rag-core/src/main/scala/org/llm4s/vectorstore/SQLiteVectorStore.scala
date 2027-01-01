package org.llm4s.vectorstore

import org.llm4s.types.Result
import org.llm4s.util.PrivateSqliteFile
import org.llm4s.error.ProcessingError

import org.sqlite.Function

import java.sql.{ Connection, DriverManager, PreparedStatement, ResultSet }
import scala.annotation.tailrec
import scala.collection.mutable.{ ArrayBuffer, PriorityQueue }
import scala.util.{ Try, Using }

/**
 * SQLite-based vector store implementation.
 *
 * Uses SQLite for storage with in-memory cosine similarity computation.
 * Suitable for development, testing, and small-to-medium datasets
 * (up to ~100K vectors depending on dimensions).
 *
 * Features:
 * - File-based or in-memory storage
 * - ACID transactions: every operation runs alone on the store's one connection, so a batch is never
 *   interleaved with another thread's write (#3007)
 * - No external dependencies beyond SQLite
 *
 * Limitations:
 * - Vector similarity computed in Scala (not accelerated)
 * - All matching embeddings scored during search
 * - No built-in sharding or replication
 *
 * For production with larger datasets, consider pgvector or Qdrant.
 *
 * @param dbPath Path to SQLite database file
 * @param connection The database connection
 */
final class SQLiteVectorStore private (
  val dbPath: String,
  private val connection: Connection
) extends VectorStore {

  // Initialize schema on creation
  initializeSchema()

  private def initializeSchema(): Unit =
    Using.resource(connection.createStatement()) { stmt =>
      // Main vectors table
      stmt.execute(
        """CREATE TABLE IF NOT EXISTS vectors (
          |  id TEXT PRIMARY KEY,
          |  embedding BLOB NOT NULL,
          |  embedding_dim INTEGER NOT NULL,
          |  content TEXT,
          |  metadata TEXT,
          |  created_at INTEGER NOT NULL
          |)""".stripMargin
      )

      // Indexes for efficient queries
      stmt.execute("CREATE INDEX IF NOT EXISTS idx_vectors_dim ON vectors(embedding_dim)")
      stmt.execute("CREATE INDEX IF NOT EXISTS idx_vectors_created ON vectors(created_at)")

      // Earlier versions kept a copy of each record's content in an FTS5 table that no query read; deleting from it
      // scanned the table once per record (#3007). `SQLiteKeywordIndex` is the keyword search.
      stmt.execute("DROP TABLE IF EXISTS vectors_fts")

      // Schema version tracking
      stmt.execute(
        """CREATE TABLE IF NOT EXISTS schema_version (
          |  version INTEGER PRIMARY KEY,
          |  applied_at INTEGER NOT NULL
          |)""".stripMargin
      )

      // Insert initial version if not exists
      Using.resource(stmt.executeQuery("SELECT COUNT(*) FROM schema_version")) { rs =>
        rs.next()
        if (rs.getInt(1) == 0) {
          stmt.execute(s"INSERT INTO schema_version (version, applied_at) VALUES (1, ${System.currentTimeMillis()})")
        }
      }
    }

  override def upsert(record: VectorRecord): Result[Unit] = locked {
    Try {
      val sql =
        """INSERT OR REPLACE INTO vectors
          |(id, embedding, embedding_dim, content, metadata, created_at)
          |VALUES (?, ?, ?, ?, ?, ?)""".stripMargin

      Using.resource(connection.prepareStatement(sql)) { stmt =>
        stmt.setString(1, record.id)
        stmt.setBytes(2, SQLiteVectorStore.serializeEmbedding(record.embedding))
        stmt.setInt(3, record.dimensions)
        record.content match {
          case Some(c) => stmt.setString(4, c)
          case None    => stmt.setNull(4, java.sql.Types.VARCHAR)
        }
        stmt.setString(5, SQLiteVectorStore.serializeMetadata(record.metadata))
        stmt.setLong(6, System.currentTimeMillis())
        stmt.executeUpdate()
        ()
      }
    }.toEither.left.map(e => ProcessingError("sqlite-vector-store", s"Failed to upsert: ${e.getMessage}"))
  }

  override def upsertBatch(records: Seq[VectorRecord]): Result[Unit] = locked {
    if (records.isEmpty) Right(())
    else {
      val result = withTransaction {
        val sql =
          """INSERT OR REPLACE INTO vectors
            |(id, embedding, embedding_dim, content, metadata, created_at)
            |VALUES (?, ?, ?, ?, ?, ?)""".stripMargin

        Using.resource(connection.prepareStatement(sql)) { stmt =>
          val now = System.currentTimeMillis()
          records.foreach { record =>
            stmt.setString(1, record.id)
            stmt.setBytes(2, SQLiteVectorStore.serializeEmbedding(record.embedding))
            stmt.setInt(3, record.dimensions)
            record.content match {
              case Some(c) => stmt.setString(4, c)
              case None    => stmt.setNull(4, java.sql.Types.VARCHAR)
            }
            stmt.setString(5, SQLiteVectorStore.serializeMetadata(record.metadata))
            stmt.setLong(6, now)
            stmt.addBatch()
          }
          stmt.executeBatch()
        }
      }
      result.left
        .map(e => ProcessingError("sqlite-vector-store", s"Failed to upsert batch: ${e.getMessage}"))
        .map(_ => ())
    }
  }

  override def search(
    queryVector: Array[Float],
    topK: Int,
    filter: Option[MetadataFilter]
  ): Result[Seq[ScoredRecord]] = locked {
    // Only rows of the query's dimension are scored: a store may hold several, and a row of another dimension is no
    // match at all (#3007). A query whose dimension no row has, in a store that holds rows, is refused.
    val dim = queryVector.length
    Try {
      val (whereClause, params) = filter.map(filterToSql).getOrElse(("1=1", Seq.empty))
      val sql                   = s"SELECT * FROM vectors WHERE embedding_dim = ? AND ($whereClause)"

      Using.resource(connection.prepareStatement(sql)) { stmt =>
        stmt.setInt(1, dim)
        params.zipWithIndex.foreach { case (param, idx) =>
          setParameter(stmt, idx + 2, param)
        }

        Using.resource(stmt.executeQuery()) { rs =>
          // The greatest element under the result ordering is the worst kept result.
          // Ties stay in id order, including at the topK boundary.
          val resultOrder = Ordering.by[ScoredRecord, (Double, String)](r => (-r.score, r.record.id))
          val candidates  = PriorityQueue.empty[ScoredRecord](resultOrder)
          while (rs.next()) {
            val record = rowToRecord(rs)
            // vectors with no direction to compare (a zero vector, as pgvector's NaN distance, #3006) score 0
            val score = SearchScores.cosine(queryVector, record.embedding).fold(0.0)(VectorScores.fromCosine)
            candidates.enqueue(ScoredRecord(record, score))
            if (candidates.size > topK) candidates.dequeue()
          }
          candidates.toSeq.sorted(resultOrder)
        }
      }
    }.toEither.left
      .map(e => ProcessingError("sqlite-vector-store", s"Search failed: ${e.getMessage}"))
      .flatMap(results => if (results.nonEmpty) Right(results) else dimensionMismatch(dim).toLeft(results))
  }

  /** The error for a query of `dim` dimensions in a store that holds rows, none of that dimension. */
  private def dimensionMismatch(dim: Int): Option[ProcessingError] =
    Try {
      Using.resource(
        connection.prepareStatement(
          "SELECT embedding_dim FROM vectors WHERE NOT EXISTS (SELECT 1 FROM vectors WHERE embedding_dim = ?) LIMIT 1"
        )
      ) { stmt =>
        stmt.setInt(1, dim)
        Using.resource(stmt.executeQuery())(rs => Option.when(rs.next())(rs.getInt(1)))
      }
    }.toOption.flatten.map(stored =>
      ProcessingError(
        "sqlite-vector-store",
        s"Dimension mismatch: query vector has $dim dimensions, but stored vectors have $stored dimensions"
      )
    )

  override def get(id: String): Result[Option[VectorRecord]] = locked {
    Try {
      Using.resource(connection.prepareStatement("SELECT * FROM vectors WHERE id = ?")) { stmt =>
        stmt.setString(1, id)
        Using.resource(stmt.executeQuery()) { rs =>
          if (rs.next()) Some(rowToRecord(rs))
          else None
        }
      }
    }.toEither.left.map(e => ProcessingError("sqlite-vector-store", s"Failed to get: ${e.getMessage}"))
  }

  override def getBatch(ids: Seq[String]): Result[Seq[VectorRecord]] = locked {
    if (ids.isEmpty) Right(Seq.empty)
    else {
      Try {
        // in chunks below SQLite's bound-variable limit (#3007)
        ids.grouped(SQLiteVectorStore.MaxIdsPerStatement).toSeq.flatMap { chunk =>
          val placeholders = chunk.map(_ => "?").mkString(",")
          val sql          = s"SELECT * FROM vectors WHERE id IN ($placeholders)"

          Using.resource(connection.prepareStatement(sql)) { stmt =>
            chunk.zipWithIndex.foreach { case (id, idx) =>
              stmt.setString(idx + 1, id)
            }
            Using.resource(stmt.executeQuery()) { rs =>
              val records = ArrayBuffer.empty[VectorRecord]
              while (rs.next())
                records += rowToRecord(rs)
              records.toSeq
            }
          }
        }
      }.toEither.left.map(e => ProcessingError("sqlite-vector-store", s"Failed to get batch: ${e.getMessage}"))
    }
  }

  override def delete(id: String): Result[Unit] = locked {
    Try {
      Using.resource(connection.prepareStatement("DELETE FROM vectors WHERE id = ?")) { stmt =>
        stmt.setString(1, id)
        stmt.executeUpdate()
        ()
      }
    }.toEither.left.map(e => ProcessingError("sqlite-vector-store", s"Failed to delete: ${e.getMessage}"))
  }

  override def deleteBatch(ids: Seq[String]): Result[Unit] = locked {
    if (ids.isEmpty) Right(())
    else
      withTransaction {
        // in chunks below SQLite's bound-variable limit, in one transaction (#3007)
        ids.grouped(SQLiteVectorStore.MaxIdsPerStatement).foreach { chunk =>
          val placeholders = chunk.map(_ => "?").mkString(",")
          Using.resource(connection.prepareStatement(s"DELETE FROM vectors WHERE id IN ($placeholders)")) { stmt =>
            chunk.zipWithIndex.foreach { case (id, idx) => stmt.setString(idx + 1, id) }
            stmt.executeUpdate()
          }
        }
      }.left.map(e => ProcessingError("sqlite-vector-store", s"Failed to delete batch: ${e.getMessage}"))
  }

  override def deleteByPrefix(prefix: String): Result[Long] = locked {
    Try {
      // one statement, however many ids match (#3007)
      Using.resource(connection.prepareStatement("DELETE FROM vectors WHERE id GLOB ?")) { stmt =>
        stmt.setString(1, SqlLikePattern.globPrefix(prefix))
        stmt.executeUpdate().toLong
      }
    }.toEither.left.map(e => ProcessingError("sqlite-vector-store", s"Failed to delete by prefix: ${e.getMessage}"))
  }

  override def deleteByFilter(filter: MetadataFilter): Result[Long] = locked {
    Try {
      val (whereClause, params) = filterToSql(filter)
      val deleteSql             = s"DELETE FROM vectors WHERE $whereClause"
      Using.resource(connection.prepareStatement(deleteSql)) { stmt =>
        params.zipWithIndex.foreach { case (param, idx) =>
          setParameter(stmt, idx + 1, param)
        }
        stmt.executeUpdate().toLong
      }
    }.toEither.left.map(e => ProcessingError("sqlite-vector-store", s"Failed to delete by filter: ${e.getMessage}"))
  }

  override def count(filter: Option[MetadataFilter]): Result[Long] = locked {
    Try {
      val (whereClause, params) = filter.map(filterToSql).getOrElse(("1=1", Seq.empty))
      val sql                   = s"SELECT COUNT(*) FROM vectors WHERE $whereClause"

      Using.resource(connection.prepareStatement(sql)) { stmt =>
        params.zipWithIndex.foreach { case (param, idx) =>
          setParameter(stmt, idx + 1, param)
        }
        Using.resource(stmt.executeQuery()) { rs =>
          rs.next()
          rs.getLong(1)
        }
      }
    }.toEither.left.map(e => ProcessingError("sqlite-vector-store", s"Failed to count: ${e.getMessage}"))
  }

  override def list(limit: Int, offset: Int, filter: Option[MetadataFilter]): Result[Seq[VectorRecord]] =
    // SQLite reads `LIMIT -1` as no limit, so a `limit` of zero or less must not reach it (#4098)
    if (limit <= 0) Right(Seq.empty) else listRows(limit, offset, filter)

  private def listRows(limit: Int, offset: Int, filter: Option[MetadataFilter]): Result[Seq[VectorRecord]] = locked {
    Try {
      val (whereClause, params) = filter.map(filterToSql).getOrElse(("1=1", Seq.empty))
      val sql = s"SELECT * FROM vectors WHERE $whereClause ORDER BY created_at, rowid LIMIT ? OFFSET ?"

      Using.resource(connection.prepareStatement(sql)) { stmt =>
        params.zipWithIndex.foreach { case (param, idx) =>
          setParameter(stmt, idx + 1, param)
        }
        stmt.setInt(params.size + 1, limit)
        stmt.setInt(params.size + 2, offset)

        Using.resource(stmt.executeQuery()) { rs =>
          val records = ArrayBuffer.empty[VectorRecord]
          while (rs.next())
            records += rowToRecord(rs)
          records.toSeq
        }
      }
    }.toEither.left.map(e => ProcessingError("sqlite-vector-store", s"Failed to list: ${e.getMessage}"))
  }

  /**
   * Every record, by id (#4419): `id` is the primary key, so each page starts after the last id read, every page costs
   * the same, and a record deleted meanwhile shifts nothing.
   */
  override private[llm4s] def foreachPage(pageSize: Int)(visit: Seq[VectorRecord] => Result[Unit]): Result[Long] =
    VectorStore.Cursor.checked(pageSize)(VectorStore.Cursor.walk[String](None)(pageAfter(_, pageSize))(visit))

  private def pageAfter(after: Option[String], pageSize: Int): Result[(Seq[VectorRecord], Option[String])] = locked {
    Try {
      val where = if (after.isDefined) "WHERE id > ? " else ""
      Using.resource(connection.prepareStatement(s"SELECT * FROM vectors ${where}ORDER BY id LIMIT ?")) { stmt =>
        after.foreach(stmt.setString(1, _))
        stmt.setInt(if (after.isDefined) 2 else 1, pageSize)
        Using.resource(stmt.executeQuery()) { rs =>
          val records = ArrayBuffer.empty[VectorRecord]
          while (rs.next())
            records += rowToRecord(rs)
          records.toSeq
        }
      }
    }.toEither.left
      .map(e => ProcessingError("sqlite-vector-store", s"Failed to list: ${e.getMessage}"))
      .map(records => (records, if (records.size < pageSize) None else records.lastOption.map(_.id)))
  }

  override def clear(): Result[Unit] = locked {
    Try {
      Using.resource(connection.createStatement()) { stmt =>
        stmt.execute("DELETE FROM vectors")
        () // Return Unit explicitly
      }
    }.toEither.left.map(e => ProcessingError("sqlite-vector-store", s"Failed to clear: ${e.getMessage}"))
  }

  override def stats(): Result[VectorStoreStats] = locked {
    Try {
      Using.resource(connection.createStatement()) { stmt =>
        val total = Using.resource(stmt.executeQuery("SELECT COUNT(*) FROM vectors")) { rs =>
          rs.next()
          rs.getLong(1)
        }

        val dims = Using.resource(stmt.executeQuery("SELECT DISTINCT embedding_dim FROM vectors")) { rs =>
          val buffer = ArrayBuffer.empty[Int]
          while (rs.next())
            buffer += rs.getInt(1)
          buffer.toSet
        }

        // Approximate size (SQLite page_count * page_size)
        val size = Try {
          val pageCount = Using.resource(stmt.executeQuery("PRAGMA page_count")) { rs =>
            rs.next()
            rs.getLong(1)
          }
          val pageSize = Using.resource(stmt.executeQuery("PRAGMA page_size")) { rs =>
            rs.next()
            rs.getLong(1)
          }
          Some(pageCount * pageSize)
        }.getOrElse(None)

        VectorStoreStats(
          totalRecords = total,
          dimensions = dims,
          sizeBytes = size
        )
      }
    }.toEither.left.map(e => ProcessingError("sqlite-vector-store", s"Failed to get stats: ${e.getMessage}"))
  }

  override def close(): Unit = locked {
    if (!connection.isClosed) {
      connection.close()
    }
  }

  // ============================================================
  // Helper Methods
  // ============================================================

  /** Runs `block` alone on the store's one connection: operations from several threads never interleave (#3007). */
  private def locked[A](block: => A): A = connection.synchronized(block)

  /**
   * Runs `block` in one transaction, committing on success and rolling back on failure, and restores autocommit
   * whatever happens (#3007). A failed commit is a failure, not an exception out of a `Result` API. The store's lock
   * is held throughout, so no other operation joins the transaction.
   */
  private def withTransaction[A](block: => A): Either[Throwable, A] = connection.synchronized {
    val outcome = Try(connection.setAutoCommit(false))
      .flatMap(_ => Try(block))
      .flatMap(a => Try(connection.commit()).map(_ => a))
      .recoverWith { case failure =>
        Try(connection.rollback())
        scala.util.Failure(failure)
      }
    Try(connection.setAutoCommit(true))
    outcome.toEither
  }

  private def rowToRecord(rs: ResultSet): VectorRecord = {
    val embeddingBytes = rs.getBytes("embedding")
    val embedding      = SQLiteVectorStore.deserializeEmbedding(embeddingBytes)
    val content        = Option(rs.getString("content")).filter(_.nonEmpty)
    val metadata       = SQLiteVectorStore.deserializeMetadata(rs.getString("metadata"))

    VectorRecord(
      id = rs.getString("id"),
      embedding = embedding,
      content = content,
      metadata = metadata
    )
  }

  /**
   * Whether the metadata has an entry with the bound key that meets `condition`. The key is compared as a value, not
   * as a JSON path, which cannot name every key. Rows an earlier version wrote are read by the same Scala code as
   * `rowToRecord` uses, so a filter sees what a read returns.
   */
  private def metadataEntry(condition: String): String =
    s"EXISTS (SELECT 1 FROM json_each(${SQLiteVectorStore.metadataJson}) WHERE key = ? AND type = 'text' AND $condition)"

  private def filterToSql(filter: MetadataFilter): (String, Seq[Any]) = filter match {
    case MetadataFilter.All => ("1=1", Seq.empty)

    case MetadataFilter.Equals(key, value) =>
      (metadataEntry("value = ?"), Seq(key, value))

    case MetadataFilter.Contains(key, substring) =>
      // instr is a literal, case-sensitive substring test: LIKE would read % and _ as wildcards
      (metadataEntry("instr(value, ?) > 0"), Seq(key, substring))

    case MetadataFilter.HasKey(key) =>
      (metadataEntry("1=1"), Seq(key))

    case MetadataFilter.In(_, values) if values.isEmpty =>
      ("1=0", Seq.empty)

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

    case MetadataFilter.ContainsAny(_, values) if values.isEmpty =>
      ("1=0", Seq.empty)

    case MetadataFilter.ContainsAny(key, values) =>
      (metadataEntry(ListMetadata.sqliteAny(values.size)), Seq(key) ++ values.toSeq)

    case MetadataFilter.ContainsAll(key, values) =>
      (metadataEntry(ListMetadata.sqliteAll(values.size)), Seq(key) ++ values.toSeq)

    case MetadataFilter.And(left, right) =>
      val (leftSql, leftParams)   = filterToSql(left)
      val (rightSql, rightParams) = filterToSql(right)
      (s"($leftSql AND $rightSql)", leftParams ++ rightParams)

    case MetadataFilter.Or(left, right) =>
      val (leftSql, leftParams)   = filterToSql(left)
      val (rightSql, rightParams) = filterToSql(right)
      (s"($leftSql OR $rightSql)", leftParams ++ rightParams)

    case MetadataFilter.Not(inner) =>
      val (innerSql, innerParams) = filterToSql(inner)
      (s"NOT ($innerSql)", innerParams)
  }

  /** A range filter: the entry's text is a number (`NumericMetadata`) that compares as asked. An unusable bound selects nothing. */
  private def range(key: String, op: String, bound: Double): (String, Seq[Any]) =
    if (NumericMetadata.usable(bound))
      (metadataEntry(NumericMetadata.sqlite(op)), Seq(key, NumericMetadata.text(bound)))
    else ("1=0", Seq.empty)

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

object SQLiteVectorStore {

  /** sqlite-jdbc's pragma names: the URL parameters it takes out of a file name (#3087). */
  private[llm4s] val JdbcPragmas: Set[String] =
    org.sqlite.SQLiteConfig.Pragma.values.iterator.map(_.pragmaName).toSet

  /**
   * Create a file-based SQLite vector store.
   *
   * @param dbPath Path to SQLite database file
   * @return The vector store or error
   */
  def apply(dbPath: String): Result[SQLiteVectorStore] =
    Try {
      Class.forName("org.sqlite.JDBC")
      PrivateSqliteFile.prepare(dbPath, JdbcPragmas)
      val connection = DriverManager.getConnection(s"jdbc:sqlite:$dbPath")
      openOn(dbPath, connection)
    }.toEither.left.map(e => ProcessingError("sqlite-vector-store", s"Failed to create store: ${e.getMessage}"))

  /**
   * Create an in-memory SQLite vector store.
   *
   * Useful for testing or temporary storage.
   *
   * @return The vector store or error
   */
  def inMemory(): Result[SQLiteVectorStore] =
    Try {
      Class.forName("org.sqlite.JDBC")
      val connection = DriverManager.getConnection("jdbc:sqlite::memory:")
      openOn(":memory:", connection)
    }.toEither.left.map(e =>
      ProcessingError("sqlite-vector-store", s"Failed to create in-memory store: ${e.getMessage}")
    )

  /** The store on `connection`, or the connection closed and the failure thrown: a leaked one keeps the file locked. */
  private def openOn(dbPath: String, connection: Connection): SQLiteVectorStore =
    Try {
      connection.setAutoCommit(true)
      Function.create(connection, OldMetadataJson, oldMetadataJson, 1, Function.FLAG_DETERMINISTIC)
      new SQLiteVectorStore(dbPath, connection)
    }.recoverWith { case failure =>
      Try(connection.close())
      scala.util.Failure(failure)
    }.get

  /** The most ids one `IN (...)` statement binds: below SQLite's limit on bound variables (999 before 3.32). */
  private[vectorstore] val MaxIdsPerStatement: Int = 500

  // ============================================================
  // Serialization Helpers
  // ============================================================

  /**
   * Starts the metadata text of every row written since 0.6.0. Up to then the text began with `{` and nothing in it was
   * escaped (#2759): parsing it as JSON would turn the `\n` of `{"path":"C:\new"}` into a line break.
   */
  private val JsonMarker = " "

  /** The SQL function giving the JSON of metadata an earlier version wrote. */
  private val OldMetadataJson = "llm4s_old_metadata_json"

  private def oldMetadataJson: Function = new Function {
    override protected def xFunc(): Unit =
      result(ujson.write(toJson(deserializeOldMetadata(value_text(0)))))
  }

  /** SQL for a row's metadata as JSON, whichever version wrote it. */
  private val metadataJson =
    s"CASE WHEN substr(metadata, 1, 1) = '$JsonMarker' AND json_valid(metadata) THEN metadata ELSE $OldMetadataJson(metadata) END"

  private def toJson(metadata: Map[String, String]): ujson.Obj =
    ujson.Obj.from(metadata.map { case (k, v) => k -> ujson.Str(String.valueOf(v)) })

  private[vectorstore] def serializeMetadata(metadata: Map[String, String]): String =
    JsonMarker + ujson.write(toJson(metadata))

  private[vectorstore] def deserializeMetadata(text: String): Map[String, String] =
    if (text != null && text.startsWith(JsonMarker)) parseJson(text).getOrElse(Map.empty)
    else deserializeOldMetadata(text)

  private def parseJson(text: String): Option[Map[String, String]] =
    Try(ujson.read(text).obj.collect { case (k, ujson.Str(v)) => k -> v }.toMap).toOption

  /** Metadata an earlier version wrote. JSON with no backslash and no repeated key means the same without escaping. */
  private def deserializeOldMetadata(text: String): Map[String, String] =
    if (text == null) Map.empty
    else if (text.contains('\\') || repeatsKey(text)) parseUnescaped(text)
    else parseJson(text).getOrElse(parseUnescaped(text))

  /**
   * Whether JSON holding only strings, with no escapes, has a key twice: it has four quotes an entry. Earlier versions
   * wrote a `Map`, so there the second is part of a value.
   */
  private def repeatsKey(text: String): Boolean =
    Try(ujson.read(text).obj).toOption.exists { entries =>
      entries.values.forall(_.strOpt.isDefined) && text.count(_ == '"') != entries.size * 4
    }

  /**
   * Reads `{"key":"value","key2":"value2"}` with nothing escaped. A key ends at the first `":"`, and a value at the
   * first `","` that a key not seen before and `":"` follow: quotes that are part of the text in that arrangement
   * cannot be told from separators.
   */
  private def parseUnescaped(text: String): Map[String, String] = {
    val entrySeparator = "\",\""
    val keySeparator   = "\":\""

    // nextKeyEnd is the key separator found for an earlier candidate: searching again for each would be quadratic
    @tailrec
    def valueEnd(body: String, from: Int, nextKeyEnd: Int, seen: Set[String]): Int = {
      val at     = body.indexOf(entrySeparator, from)
      val next   = at + entrySeparator.length
      val keyEnd = if (at < 0 || nextKeyEnd >= next) nextKeyEnd else body.indexOf(keySeparator, next)
      if (at < 0 || keyEnd < 0) body.length
      else {
        val entryEnd = body.indexOf(entrySeparator, next)
        val isKey    = (entryEnd < 0 || keyEnd < entryEnd) && !seen.contains(body.substring(next, keyEnd))
        if (isKey) at else valueEnd(body, at + 1, keyEnd, seen)
      }
    }

    @tailrec
    def entries(body: String, from: Int, read: Map[String, String]): Map[String, String] =
      body.indexOf(keySeparator, from) match {
        case -1 => read
        case keyEnd =>
          val key     = body.substring(from, keyEnd)
          val start   = keyEnd + keySeparator.length
          val end     = valueEnd(body, start, nextKeyEnd = 0, read.keySet + key)
          val updated = read.updated(key, body.substring(start, end))
          if (end == body.length) updated else entries(body, end + entrySeparator.length, updated)
      }

    if (text.length >= 7 && text.startsWith("{\"") && text.endsWith("\"}"))
      entries(text.substring(2, text.length - 2), 0, Map.empty)
    else Map.empty
  }

  private[vectorstore] def serializeEmbedding(embedding: Array[Float]): Array[Byte] = {
    val buffer = java.nio.ByteBuffer.allocate(embedding.length * 4)
    buffer.asFloatBuffer().put(embedding)
    buffer.array()
  }

  private[vectorstore] def deserializeEmbedding(bytes: Array[Byte]): Array[Float] = {
    val buffer     = java.nio.ByteBuffer.wrap(bytes)
    val floatCount = bytes.length / 4
    val embedding  = new Array[Float](floatCount)
    buffer.asFloatBuffer().get(embedding)
    embedding
  }
}
