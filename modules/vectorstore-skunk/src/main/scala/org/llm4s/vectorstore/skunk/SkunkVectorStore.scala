package org.llm4s.vectorstore.skunk

import cats.data.State
import cats.effect.{ IO, Resource }
import cats.effect.unsafe.IORuntime
import cats.syntax.all.*
import org.llm4s.error.{ ProcessingError, ValidationError }
import org.llm4s.types.Result
import org.llm4s.util.{ Redaction, SqlIdentifier }
import org.llm4s.vectorstore.{
  MetadataFilter,
  PgHnswIndex,
  PgIdentifiers,
  PgMetadataFilterSql,
  PgMetadataJson,
  PgVectorTableSchema,
  PostgresVectorHelpers,
  ScoredRecord,
  SqlLikePattern,
  VectorRecord,
  VectorScores,
  VectorStore,
  VectorStoreStats
}
import _root_.skunk.*
import _root_.skunk.codec.all.*
import _root_.skunk.data.{ Arr, Completion }
import _root_.skunk.exception.{ PostgresErrorException, SkunkException }
import _root_.skunk.implicits.*
import _root_.skunk.util.Origin

/**
 * A pgvector store over a Skunk session pool, on the table `PgVectorStore` uses, so each reads the other's data.
 *
 * Each operation takes its own session and no session is shared between fibers. Writes of several rows run in a
 * transaction. The pool belongs to the caller: this store never closes it.
 */
final class SkunkVectorStore private (pool: Resource[IO, Session[IO]], val tableName: String) {

  private val Columns = "id, embedding::text, content, metadata::text"

  private val row: Decoder[(String, String, Option[String], Option[String])] = text *: text *: text.opt *: text.opt

  private val scoredRow = text *: text *: text.opt *: text.opt *: float8

  private val upsertCommand =
    sql"""INSERT INTO #$tableName (id, embedding, embedding_dim, content, metadata, created_at)
          VALUES ($text, $text::vector, $int4, ${text.opt}, $text::jsonb, clock_timestamp())
          ON CONFLICT (id) DO UPDATE SET
            embedding = EXCLUDED.embedding,
            embedding_dim = EXCLUDED.embedding_dim,
            content = EXCLUDED.content,
            metadata = EXCLUDED.metadata,
            created_at = clock_timestamp()""".command

  def upsert(record: VectorRecord): IO[Result[Unit]] =
    attempt("upsert")(pool.use(_.execute(upsertCommand)(arguments(record)).void))

  /** All of `records` or none of them. */
  def upsertBatch(records: Seq[VectorRecord]): IO[Result[Unit]] =
    if (records.isEmpty) IO.pure(Right(()))
    else
      attempt("upsert batch")(pool.use { session =>
        session.transaction.use { _ =>
          session
            .prepare(upsertCommand)
            .flatMap(prepared => records.toList.traverse_(r => prepared.execute(arguments(r))))
        }
      })

  def search(queryVector: Array[Float], topK: Int, filter: Option[MetadataFilter]): IO[Result[Seq[ScoredRecord]]] =
    withFilter("search", filter) { (session, where, params) =>
      val dim    = queryVector.length
      val vector = PostgresVectorHelpers.embeddingToString(queryVector)
      // As `PgHnswSearch.prepare`, but local to the transaction, so no setting outlives it on a pooled session
      session.transaction.use { _ =>
        for {
          ordered <- searchType(session, dim)
          _       <- setLocal(session, "hnsw.ef_search", math.max(40, math.min(1000, topK)).toString)
          _       <- iterativeScan(session)
          statement = s"SELECT $Columns, (embedding::vector($dim)) <=> ?::vector($dim) AS distance " +
            s"FROM $tableName WHERE embedding_dim = $dim AND ($where) " +
            s"ORDER BY (embedding::$ordered) <=> ?::$ordered LIMIT ?::text::int"
          args = vector +: params :+ vector :+ topK.toString
          rows <- session.execute(dynamic(statement, args.size).query(scoredRow))(args.toList)
          scored <- rows.traverse { case (id, embedding, content, metadata, distance) =>
            record(id, embedding, content, metadata).map(ScoredRecord(_, VectorScores.fromCosineDistance(distance)))
          }
        } yield scored.sortBy(r => (-r.score, r.record.id)): Seq[ScoredRecord]
      }
    }.flatMap {
      case Right(found) if found.isEmpty => dimensionMismatch(queryVector.length).map(_.toLeft(found))
      case other                         => IO.pure(other)
    }

  def get(id: String): IO[Result[Option[VectorRecord]]] =
    attempt("get")(pool.use { session =>
      session
        .option(sql"SELECT #$Columns FROM #$tableName WHERE id = $text".query(row))(id)
        .flatMap(_.traverse { case (i, e, c, m) => record(i, e, c, m) })
    })

  def getBatch(ids: Seq[String]): IO[Result[Seq[VectorRecord]]] =
    if (ids.isEmpty) IO.pure(Right(Seq.empty))
    else
      attempt("get batch")(pool.use { session =>
        session
          .execute(sql"SELECT #$Columns FROM #$tableName WHERE id = ANY(${_text})".query(row))(Arr(ids*))
          .flatMap(_.traverse { case (i, e, c, m) => record(i, e, c, m) })
          .widen[Seq[VectorRecord]]
      })

  def delete(id: String): IO[Result[Unit]] =
    attempt("delete")(pool.use(_.execute(sql"DELETE FROM #$tableName WHERE id = $text".command)(id).void))

  def deleteBatch(ids: Seq[String]): IO[Result[Unit]] =
    if (ids.isEmpty) IO.pure(Right(()))
    else
      attempt("delete batch")(
        pool.use(_.execute(sql"DELETE FROM #$tableName WHERE id = ANY(${_text})".command)(Arr(ids*)).void)
      )

  def deleteByPrefix(prefix: String): IO[Result[Long]] =
    attempt("delete by prefix")(pool.use { session =>
      val statement = s"DELETE FROM $tableName WHERE id LIKE ? ${SqlLikePattern.EscapeClause}"
      session.execute(dynamic(statement, 1).command)(List(SqlLikePattern.prefix(prefix))).map(deleted)
    })

  def deleteByFilter(filter: MetadataFilter): IO[Result[Long]] =
    withFilter("delete by filter", Some(filter)) { (session, where, params) =>
      session.execute(dynamic(s"DELETE FROM $tableName WHERE $where", params.size).command)(params.toList).map(deleted)
    }

  def count(filter: Option[MetadataFilter]): IO[Result[Long]] =
    withFilter("count", filter) { (session, where, params) =>
      session.unique(dynamic(s"SELECT COUNT(*) FROM $tableName WHERE $where", params.size).query(int8))(params.toList)
    }

  def list(limit: Int, offset: Int, filter: Option[MetadataFilter]): IO[Result[Seq[VectorRecord]]] =
    withFilter("list", filter) { (session, where, params) =>
      val statement = s"SELECT $Columns FROM $tableName WHERE $where " +
        "ORDER BY created_at, id LIMIT ?::text::int OFFSET ?::text::int"
      val args = params :+ limit.toString :+ offset.toString
      session
        .execute(dynamic(statement, args.size).query(row))(args.toList)
        .flatMap(_.traverse { case (i, e, c, m) => record(i, e, c, m) })
        .widen[Seq[VectorRecord]]
    }

  def clear(): IO[Result[Unit]] =
    attempt("clear")(pool.use(_.execute(sql"TRUNCATE TABLE #$tableName".command).void))

  def stats(): IO[Result[VectorStoreStats]] =
    attempt("get stats")(pool.use { session =>
      for {
        total <- session.unique(sql"SELECT COUNT(*) FROM #$tableName".query(int8))
        dims  <- session.execute(sql"SELECT DISTINCT embedding_dim FROM #$tableName".query(int4))
        size <- session.unique(sql"SELECT pg_total_relation_size($text::text::regclass)".query(int8))(tableName).attempt
      } yield VectorStoreStats(totalRecords = total, dimensions = dims.toSet, sizeBytes = size.toOption)
    })

  /** This store as a blocking [[VectorStore]], for code that takes one. Do not call it from a compute thread. */
  def blocking(implicit runtime: IORuntime): VectorStore = new VectorStore {
    private def run[A](io: IO[A]): A = io.unsafeRunSync()

    def upsert(record: VectorRecord): Result[Unit]            = run(SkunkVectorStore.this.upsert(record))
    def upsertBatch(records: Seq[VectorRecord]): Result[Unit] = run(SkunkVectorStore.this.upsertBatch(records))
    def get(id: String): Result[Option[VectorRecord]]         = run(SkunkVectorStore.this.get(id))
    def getBatch(ids: Seq[String]): Result[Seq[VectorRecord]] = run(SkunkVectorStore.this.getBatch(ids))
    def delete(id: String): Result[Unit]                      = run(SkunkVectorStore.this.delete(id))
    def deleteBatch(ids: Seq[String]): Result[Unit]           = run(SkunkVectorStore.this.deleteBatch(ids))
    def deleteByPrefix(prefix: String): Result[Long]          = run(SkunkVectorStore.this.deleteByPrefix(prefix))
    def deleteByFilter(filter: MetadataFilter): Result[Long]  = run(SkunkVectorStore.this.deleteByFilter(filter))
    def count(filter: Option[MetadataFilter]): Result[Long]   = run(SkunkVectorStore.this.count(filter))
    def clear(): Result[Unit]                                 = run(SkunkVectorStore.this.clear())
    def stats(): Result[VectorStoreStats]                     = run(SkunkVectorStore.this.stats())
    def close(): Unit                                         = ()

    def search(queryVector: Array[Float], topK: Int, filter: Option[MetadataFilter]): Result[Seq[ScoredRecord]] =
      run(SkunkVectorStore.this.search(queryVector, topK, filter))

    def list(limit: Int, offset: Int, filter: Option[MetadataFilter]): Result[Seq[VectorRecord]] =
      run(SkunkVectorStore.this.list(limit, offset, filter))
  }

  private def arguments(r: VectorRecord) =
    (
      r.id,
      PostgresVectorHelpers.embeddingToString(r.embedding),
      r.dimensions,
      r.content,
      PgMetadataJson.write(r.metadata)
    )

  /** A statement built at run time, with `size` text parameters written as `?`. Values are never put in its text. */
  private def dynamic(statement: String, size: Int): Fragment[List[String]] =
    Fragment(
      List(Right(State((first: Int) => (first + size, Placeholders.number(statement, first))))),
      text.list(size),
      Origin.unknown
    )

  private def record(
    id: String,
    embedding: String,
    content: Option[String],
    metadata: Option[String]
  ): IO[VectorRecord] =
    IO.fromEither(
      PostgresVectorHelpers
        .stringToEmbedding(embedding)
        .map(e => VectorRecord(id, e, content.filter(_.nonEmpty), PgMetadataJson.read(metadata.orNull)))
        .left
        .map(error => new IllegalStateException(error.message))
    )

  private def deleted(completion: Completion): Long = completion match {
    case Completion.Delete(n) => n.toLong
    case _                    => 0L
  }

  private def withFilter[A](action: String, filter: Option[MetadataFilter])(
    run: (Session[IO], String, Seq[String]) => IO[A]
  ): IO[Result[A]] = {
    val (where, params) = filter.fold(("TRUE", Seq.empty[String]))(PgMetadataFilterSql.apply)
    val castsText       = filter.exists(f => MetadataFilter.usesTime(f) || MetadataFilter.usesList(f))
    attempt(action)(pool.use { session =>
      val tooOld =
        if (!castsText) IO.pure(false)
        else session.unique(sql"SELECT current_setting('server_version_num')".query(text)).map(_.toInt < 160000)
      tooOld.flatMap {
        case true =>
          IO.pure(
            Left(ValidationError("filter", "CompareTime, ContainsAny and ContainsAll need PostgreSQL 16 or later"))
          )
        case false => run(session, where, params).map(Right(_))
      }
    }).map(_.flatMap(identity))
  }

  private def setLocal(session: Session[IO], name: String, value: String): IO[Unit] =
    session.unique(sql"SELECT set_config($text, $text, true)".query(text))((name, value)).void

  private def iterativeScan(session: Session[IO]): IO[Unit] =
    session.option(sql"SELECT extversion FROM pg_extension WHERE extname = 'vector'".query(text)).flatMap { version =>
      val atLeast08 = version.map(_.split('.').toList.flatMap(_.toIntOption)).exists {
        case major :: minor :: _ => major > 0 || minor >= 8
        case _                   => false
      }
      setLocal(session, "hnsw.iterative_scan", "relaxed_order").whenA(atLeast08)
    }

  /** As `PgHnswIndex.searchType`: above 2,000 dimensions, `halfvec` once such an index is there to use. */
  private def searchType(session: Session[IO], dim: Int): IO[String] =
    if (dim <= PgHnswIndex.MaxVectorDimensions || dim > PgHnswIndex.MaxIndexedDimensions) IO.pure(s"vector($dim)")
    else {
      val names = List(s"_hnsw_$dim", s"_hnsw_${dim}_new").map(PgIdentifiers.index(tableName, _))
      names
        .existsM(name =>
          session
            .option(sql"SELECT indisvalid FROM pg_index WHERE indexrelid = to_regclass($text::text)".query(bool))(name)
            .map(_.contains(true))
        )
        .map(indexed => if (indexed) s"halfvec($dim)" else s"vector($dim)")
    }

  private def dimensionMismatch(dim: Int): IO[Option[ProcessingError]] =
    pool
      .use(
        _.option(
          sql"""SELECT embedding_dim FROM #$tableName
                WHERE NOT EXISTS (SELECT 1 FROM #$tableName WHERE embedding_dim = $int4) LIMIT 1""".query(int4)
        )(dim)
      )
      .map(
        _.map(stored =>
          failure(s"Dimension mismatch: query vector has $dim dimensions, but stored vectors have $stored dimensions")
        )
      )
      .handleError(_ => None)

  private def failure(message: String): ProcessingError = ProcessingError("skunk-vector-store", message)

  /** Errors as values; cancellation is not caught. A server error is named by its code: its details can quote rows. */
  private def attempt[A](action: String)(io: IO[A]): IO[Result[A]] =
    io.attempt.map(_.left.map(SkunkVectorStore.failed(action, _)))
}

object SkunkVectorStore {

  /** Do not attach the exception as a cause: Skunk's full diagnostic can contain SQL, arguments and source paths. */
  private def failed(action: String, error: Throwable): ProcessingError = {
    val details = error match {
      case e: PostgresErrorException => s"SQLSTATE ${e.code}"
      case e: SkunkException         => Redaction.scrubKnown(e.message)
      case e                         => Redaction.scrubKnown(String.valueOf(e.getMessage))
    }
    ProcessingError("skunk-vector-store", s"Failed to $action: $details")
  }

  /**
   * A store on `tableName`, creating the table and its indexes if they are missing.
   *
   * @param pool sessions, such as `Session.Builder[IO].pooled(...)` gives; the caller owns it
   */
  def create(pool: Resource[IO, Session[IO]], tableName: String = "vectors"): IO[Result[SkunkVectorStore]] =
    SqlIdentifier.validate(tableName, "skunk-vector-store") match {
      case Left(error) => IO.pure(Left(error))
      case Right(_) =>
        pool
          .use { session =>
            PgVectorTableSchema
              .statements(tableName)
              .toList
              .traverse_(statement => session.execute(sql"#$statement".command))
          }
          .attempt
          .map(
            _.bimap(
              e => failed("create the table", e),
              _ => new SkunkVectorStore(pool, tableName)
            )
          )
    }
}
