package org.llm4s.rag.permissions.pg

import org.llm4s.it.Tier
import org.llm4s.it.tags.Docker
import org.llm4s.types.Result
import org.llm4s.vectorstore._
import org.llm4s.vectorstore.testkit.KeywordIndexContract
import org.slf4j.LoggerFactory
import org.scalatest.funsuite.AnyFunSuite

import java.sql.{ Connection, DriverManager, PreparedStatement }
import java.util.concurrent.atomic.AtomicLong
import scala.util.{ Try, Using }

/** The smallest [[KeywordIndex]] over [[Bm25Backend]], so that the backend runs the keyword index contract. */
final private class Bm25ContractIndex(conn: Connection, table: String) extends KeywordIndex {

  private val backend =
    new Bm25Backend(1.2, 0.75, new FullTextBackend(PgKeywordSearchOptions.default, LoggerFactory.getLogger(getClass)))

  Using.resource(conn.createStatement()) { s =>
    s.execute("CREATE EXTENSION IF NOT EXISTS vector")
    s.execute(s"CREATE TABLE $table (id text PRIMARY KEY, content text, metadata jsonb NOT NULL DEFAULT '{}')")
  }
  backend.initialize(conn, table).fold(e => sys.error(e.message), identity)

  private def attempt[A](body: => A): Result[A] =
    Try(body).toEither.left.map(e => org.llm4s.error.ProcessingError("bm25-contract", e.getMessage))

  private def update(sql: String, params: String*): Int =
    Using.resource(conn.prepareStatement(sql)) { s =>
      params.zipWithIndex.foreach { case (p, i) => s.setString(i + 1, p) }
      s.executeUpdate()
    }

  override def index(doc: KeywordDocument): Result[Unit] = attempt {
    update(
      s"INSERT INTO $table (id, content, metadata) VALUES (?, ?, ?::jsonb) " +
        "ON CONFLICT (id) DO UPDATE SET content = EXCLUDED.content, metadata = EXCLUDED.metadata",
      doc.id,
      doc.content,
      PgMetadataJson.write(doc.metadata)
    )
    ()
  }

  override def indexBatch(docs: Seq[KeywordDocument]): Result[Unit] =
    docs.foldLeft[Result[Unit]](Right(()))((acc, d) => acc.flatMap(_ => index(d)))

  override def search(query: String, topK: Int, filter: Option[MetadataFilter]): Result[Seq[KeywordSearchResult]] =
    attempt {
      val (where, params) = PgMetadataFilterSql(filter.getOrElse(MetadataFilter.All))
      val bind = (_: Connection, s: PreparedStatement, from: Int) => {
        params.zipWithIndex.foreach { case (p, i) => s.setString(from + i, p) }
        from + params.size
      }
      backend.search(conn, table, where, bind, query, topK)
    }

  // the permission index has no highlights
  override def searchWithHighlights(
    query: String,
    topK: Int,
    snippetLength: Int,
    filter: Option[MetadataFilter]
  ): Result[Seq[KeywordSearchResult]] = search(query, topK, filter)

  override def get(id: String): Result[Option[KeywordDocument]] = attempt {
    Using.resource(conn.prepareStatement(s"SELECT content, metadata FROM $table WHERE id = ?")) { s =>
      s.setString(1, id)
      Using.resource(s.executeQuery()) { rs =>
        Option.when(rs.next())(KeywordDocument(id, rs.getString(1), PgMetadataJson.read(rs.getString(2))))
      }
    }
  }

  override def delete(id: String): Result[Unit] = attempt {
    update(s"DELETE FROM $table WHERE id = ?", id)
    ()
  }

  override def deleteBatch(ids: Seq[String]): Result[Unit] =
    ids.foldLeft[Result[Unit]](Right(()))((acc, id) => acc.flatMap(_ => delete(id)))

  override def deleteByPrefix(prefix: String): Result[Long] =
    attempt(update(s"DELETE FROM $table WHERE starts_with(id, ?)", prefix).toLong)

  override def count(): Result[Long] = attempt {
    Using.resource(conn.createStatement()) { s =>
      Using.resource(s.executeQuery(s"SELECT count(*) FROM $table")) { rs =>
        rs.next()
        rs.getLong(1)
      }
    }
  }

  override def clear(): Result[Unit] = attempt {
    update(s"DELETE FROM $table")
    ()
  }

  override def stats(): Result[KeywordIndexStats] = count().map(KeywordIndexStats(_))

  override def close(): Unit = {
    Try(update(s"DROP TABLE IF EXISTS $table"))
    conn.close()
  }
}

// an object, not fields of the spec: the contract's cases are registered while the suite is constructed
private object Bm25ContractTables {
  private val run     = System.currentTimeMillis()
  private val counter = new AtomicLong()

  def next(): String = s"contract_bm25_${run}_${counter.incrementAndGet()}"
}

/** The BM25 backend passes [[KeywordIndexContract]]. Set PGTEXTSEARCH_TEST_URL to enable it. */
@Docker
class PgBm25KeywordContractSpec extends AnyFunSuite with KeywordIndexContract {

  override protected def supportsRanges: Boolean   = true
  override protected def supportsTimes: Boolean    = true
  override protected def supportsIntegers: Boolean = true
  override protected def supportsLists: Boolean    = true

  protected def newStore(): KeywordIndex = {
    val url = sys.env.get("PGTEXTSEARCH_TEST_URL")
    Tier.require(url.isDefined, "PGTEXTSEARCH_TEST_URL not set")
    val conn = DriverManager.getConnection(
      url.get,
      sys.env.getOrElse("PGVECTOR_USER", "postgres"),
      sys.env.getOrElse("PGVECTOR_PASSWORD", "postgres")
    )
    new Bm25ContractIndex(conn, Bm25ContractTables.next())
  }

  protected def releaseStore(index: KeywordIndex): Unit = index.close()

  override protected def unsupported: Map[String, String] = Map(
    "unsegmented text is found by a word inside it" ->
      "the built-in text search parser makes a run of CJK one word",
    "searchWithHighlights shows the matched term in each result" ->
      "PgSearchIndex keyword results carry no highlights"
  )
}
