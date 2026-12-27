package org.llm4s.rag.permissions.pg

import ch.qos.logback.classic.{ Level, Logger => LogbackLogger }
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.llm4s.chunking.{ ChunkMetadata, DocumentChunk }
import org.llm4s.error.ConfigurationError
import org.llm4s.it.Tier
import org.llm4s.it.tags.Docker
import org.llm4s.llmconnect.EmbeddingClient
import org.llm4s.llmconnect.model.{ EmbeddingRequest, EmbeddingResponse }
import org.llm4s.llmconnect.provider.EmbeddingProvider
import org.llm4s.model.ModelRegistryService
import org.llm4s.rag.{ RAG, RAGConfig }
import org.llm4s.rag.permissions._
import org.llm4s.security.Secret
import org.llm4s.types.Result
import org.llm4s.vectorstore.{ KeywordMatch, PgKeywordRanking, PgKeywordSearchOptions, PgVectorStore, VectorRecord }
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.slf4j.LoggerFactory

import java.sql.{ Connection, DriverManager }
import scala.collection.mutable
import scala.jdk.CollectionConverters._
import scala.util.{ Try, Using }

/**
 * A `RAG` built with `withSearchIndex(PgSearchIndex)` mixed with the plain API (#2716): plain ingest is refused
 * instead of writing rows no permission query can find, `deleteDocument` removes a document's chunks under both id
 * schemes, and permission queries run keyword search, fusion and reranking inside the permission filter.
 *
 * Each test uses its own vectors and keyword tables and collections named with a per-run suffix, so the suite does
 * not disturb the shared permission tables of other suites.
 *
 * Needs PostgreSQL with pgvector; set `PGVECTOR_TEST_URL` (CI's Docker tier provides it).
 */
@Docker
class PgSearchIndexRagConsistencySpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll {

  private given ModelRegistryService = ModelRegistryService.default().toOption.get

  private val pgUrl      = sys.env.get("PGVECTOR_TEST_URL")
  private val pgUser     = sys.env.getOrElse("PGVECTOR_USER", "postgres")
  private val pgPassword = Secret(sys.env.getOrElse("PGVECTOR_PASSWORD", "postgres"))

  private val suffix        = System.currentTimeMillis().toString
  private val createdTables = mutable.ListBuffer.empty[String]
  private val openIndexes   = mutable.ListBuffer.empty[PgSearchIndex]
  private val createdPaths  = mutable.ListBuffer.empty[CollectionPath]
  private val JdbcPattern   = """jdbc:postgresql://([^:/]+):?(\d+)?/(.+)""".r
  private val embeddings    = EmbeddingClient(new FixedEmbeddingProvider())
  private val user1         = PrincipalId.user(1)
  private val user1Auth     = UserAuthorization.forUser(user1, Set.empty)
  private val outsiderAuth  = UserAuthorization.forUser(PrincipalId.user(2), Set.empty)
  private def tableName(label: String): String = {
    val name = s"rag_consistency_${label}_$suffix"
    createdTables += name
    name
  }

  private def requirePg(): String = {
    Tier.require(pgUrl.isDefined, "PGVECTOR_TEST_URL not set")
    pgUrl.get
  }

  private def connect(url: String): Connection = DriverManager.getConnection(url, pgUser, pgPassword.reveal)

  private class FixedEmbeddingProvider extends EmbeddingProvider {
    override def embed(request: EmbeddingRequest): Result[EmbeddingResponse] =
      Right(EmbeddingResponse(embeddings = request.input.map(_ => Seq(0.1, 0.2, 0.3))))
  }

  /** A fresh index over tables of its own, its schema initialised. */
  private def newIndex(url: String, label: String): (PgSearchIndex, String) = {
    val vectorTable = tableName(label)
    val config = url match {
      case JdbcPattern(host, port, database) =>
        SearchIndex.PgConfig(
          host = host,
          port = Option(port).map(_.toInt).getOrElse(5432),
          database = database,
          user = pgUser,
          password = pgPassword,
          vectorTableName = vectorTable,
          keywordTableName = tableName(s"${label}_kw")
        )
      case other => fail(s"Unrecognised PGVECTOR_TEST_URL: $other")
    }
    val index = PgSearchIndex(config).fold(e => fail(s"Failed to create PgSearchIndex: ${e.formatted}"), identity)
    openIndexes += index
    index.initializeSchema() shouldBe Right(())
    (index, vectorTable)
  }

  private def collection(index: PgSearchIndex, name: String, readers: Set[PrincipalId] = Set.empty): CollectionPath = {
    val path = CollectionPath.unsafe(s"consistency-$name-$suffix")
    createdPaths += path
    val config =
      if (readers.isEmpty) CollectionConfig.publicLeaf(path) else CollectionConfig.restrictedLeaf(path, readers)
    index.collections.ensureExists(config).fold(e => fail(e.formatted), _ => path)
  }

  private def rag(index: PgSearchIndex, configure: RAGConfig => RAGConfig = identity): RAG =
    RAG
      .buildWithClient(configure(RAGConfig.default.withSearchIndex(index)), embeddings)
      .fold(e => fail(s"RAG.build failed: ${e.formatted}"), identity)

  private def count(url: String, table: String, where: String): Long =
    Using.resource(connect(url)) { conn =>
      Using.resource(conn.createStatement()) { stmt =>
        Using.resource(stmt.executeQuery(s"SELECT count(*) FROM $table WHERE $where")) { rs =>
          rs.next(); rs.getLong(1)
        }
      }
    }

  override def afterAll(): Unit = {
    pgUrl.foreach { url =>
      // Each base name is a vectors table, or the base of the keyword table its index creates as <base>_keyword.
      val tables = createdTables.toSeq.flatMap(t => Seq(t, s"${t}_keyword"))
      openIndexes.headOption.foreach { index =>
        createdPaths.foreach(path => PgSuiteCleanup.removeOwn(index, path, url, pgUser, pgPassword, Seq.empty))
      }
      PgSuiteCleanup.dropOwnTables(url, pgUser, pgPassword, tables)
    }
    openIndexes.foreach(i => Try(i.close()))
    super.afterAll()
  }

  "Plain ingest on a RAG with a PgSearchIndex" should "be refused, writing no row without a collection" in {
    val url              = requirePg()
    val (index, vectors) = newIndex(url, "ingest")
    val pipeline         = rag(index)
    try {
      pipeline.ingestText("Plain text.", "doc-1").left.toOption.get shouldBe a[ConfigurationError]
      pipeline.ingestChunks("doc-1", DocumentChunk.fromTexts(Seq("Plain text."))).isLeft shouldBe true
      count(url, vectors, "collection_id IS NULL") shouldBe 0L
    } finally pipeline.close()
  }

  "RAG.deleteDocument on a RAG with a PgSearchIndex" should "remove the document under both chunk id schemes" in {
    val url              = requirePg()
    val (index, vectors) = newIndex(url, "delete")
    val a                = collection(index, "delete-a")
    val b                = collection(index, "delete-b")
    val pipeline         = rag(index)
    try {
      pipeline.ingestWithPermissions(a, "doc-1", "Quarterly results.").isRight shouldBe true
      pipeline.ingestWithPermissions(b, "doc-1", "Quarterly results.").isRight shouldBe true
      pipeline.ingestWithPermissions(b, "doc-2", "Other results.").isRight shouldBe true

      // A row the plain API wrote before plain ingest was refused: `<docId>-chunk-<n>`, no collection
      val store = PgVectorStore(url, pgUser, pgPassword, vectors).fold(e => fail(e.formatted), identity)
      try
        store.upsert(
          VectorRecord("doc-1-chunk-0", Array(0.1f, 0.2f, 0.3f), Some("Quarterly results."), Map("docId" -> "doc-1"))
        ) shouldBe Right(())
      finally store.close()
      count(url, vectors, "metadata->>'docId' = 'doc-1'") shouldBe 3L

      pipeline.deleteDocument("doc-1") shouldBe Right(())

      count(url, vectors, "metadata->>'docId' = 'doc-1'") shouldBe 0L
      count(url, vectors, "metadata->>'docId' = 'doc-2'") shouldBe 1L
      pipeline
        .queryWithPermissions(UserAuthorization.Admin, CollectionPattern.All, "Quarterly results")
        .map(_.flatMap(_.metadata.get("docId")).distinct) shouldBe Right(Seq("doc-2"))
    } finally pipeline.close()
  }

  "PgSearchIndex.keywordQuery" should "match full text inside the permission filter" in {
    val url        = requirePg()
    val (index, _) = newIndex(url, "keyword")
    val open       = collection(index, "kw-open")
    val restricted = collection(index, "kw-restricted", Set(user1))
    val pipeline   = rag(index)
    try {
      pipeline.ingestWithPermissions(open, "open", "The cafeteria menu for Monday.").isRight shouldBe true
      pipeline.ingestWithPermissions(restricted, "secret", "Merger plans for Monday.").isRight shouldBe true

      def ids(auth: UserAuthorization, text: String): Seq[String] =
        index
          .keywordQuery(auth, CollectionPattern.All, text, 10, None)
          .fold(e => fail(e.formatted), _.flatMap(_.metadata.get("docId")))

      ids(user1Auth, "merger").toSet shouldBe Set("secret")
      ids(outsiderAuth, "merger") shouldBe empty
      ids(outsiderAuth, "monday").toSet shouldBe Set("open")
      ids(UserAuthorization.Admin, "monday").toSet shouldBe Set("open", "secret")
      ids(UserAuthorization.Admin, "   ") shouldBe empty
    } finally pipeline.close()
  }

  it should "answer a question whose rare word only a collection the caller cannot read holds (#4291)" in {
    val url        = requirePg()
    val (index, _) = newIndex(url, "rare")
    def reopen(options: PgKeywordSearchOptions): PgSearchIndex = {
      val opened =
        PgSearchIndex(index.pgConfig.get.copy(keywordSearch = options)).fold(e => fail(e.formatted), identity)
      openIndexes += opened
      opened
    }
    val anyTerm    = PgKeywordSearchOptions().withMatching(KeywordMatch.AnyTerm)
    val open       = collection(index, "rare-open")
    val restricted = collection(index, "rare-restricted", Set(user1))
    val pipeline   = rag(index)
    try {
      (1 to 3).foreach { i =>
        pipeline.ingestWithPermissions(open, s"open$i", "Invoice refund, refund of an invoice.").isRight shouldBe true
      }
      pipeline.ingestWithPermissions(restricted, "secret", "Zephyr is a courier.").isRight shouldBe true

      val question = "How do I get a refund when my invoice was charged twice by Zephyr?"
      def ids(index: PgSearchIndex, auth: UserAuthorization): Seq[String] =
        index
          .keywordQuery(auth, CollectionPattern.All, question, 3, None)
          .fold(e => fail(e.formatted), _.flatMap(_.metadata.get("docId")))

      ids(index, UserAuthorization.Admin) shouldBe empty // by default a chunk must hold every word
      // with one candidate the rare word alone chooses the documents, until too few of them may be read
      Seq(reopen(anyTerm), reopen(anyTerm.withMaxCandidates(1))).foreach { searched =>
        ids(searched, outsiderAuth).toSet shouldBe Set("open1", "open2", "open3")
        ids(searched, user1Auth).head shouldBe "secret"
        ids(searched, UserAuthorization.Admin).head shouldBe "secret"
      }
    } finally pipeline.close()
  }

  it should "learn which words are rare from the statistics of its full-text index (#4291)" in {
    val url              = requirePg()
    val (index, vectors) = newIndex(url, "stats")
    val open             = collection(index, "stats-open")
    val chunks           = (0 until 1200).map(i => ChunkWithEmbedding(s"common number$i", Array(0.1f, 0.2f, 0.3f), i))
    index.ingest(open, "doc", chunks, Map.empty, Set.empty).isRight shouldBe true
    Using.resource(connect(url)) { conn =>
      Using.resource(conn.createStatement())(_.execute(s"ANALYZE $vectors"))
      val terms = PgKeywordRanking.Terms(Seq("common"), Seq.empty)
      // the sample read without statistics is 1,000 rows
      PgKeywordRanking.weigh(conn, PgSearchIndex.target(vectors), terms)._1.map(_.documents) shouldBe Seq(1200.0)
    }
  }

  /** The warnings a `PgSearchIndex` logs while `body` runs. */
  private def warnings(body: => Unit): Seq[String] = {
    val logger   = LoggerFactory.getLogger(classOf[PgSearchIndex]).asInstanceOf[LogbackLogger]
    val appender = new ListAppender[ILoggingEvent]()
    appender.start()
    logger.addAppender(appender)
    try body
    finally {
      logger.detachAppender(appender)
      appender.stop()
    }
    appender.list.asScala.toSeq.filter(_.getLevel == Level.WARN).map(_.getFormattedMessage)
  }

  it should "warn, once, a role that may not read the statistics of the table it searches (#4291)" in {
    val url              = requirePg()
    val (index, vectors) = newIndex(url, "hidden")
    val open             = collection(index, "hidden-open")
    val chunks           = (0 until 20).map(i => ChunkWithEmbedding(s"common number$i", Array(0.1f, 0.2f, 0.3f), i))
    index.ingest(open, "doc", chunks, Map.empty, Set.empty).isRight shouldBe true

    val role = s"rag_reader_$suffix"
    def execute(sql: String): Unit =
      Using.resource(connect(url))(c => Using.resource(c.createStatement())(_.execute(sql)))
    def openAs(user: String, password: Secret): PgSearchIndex = {
      val anyTerm = PgKeywordSearchOptions().withMatching(KeywordMatch.AnyTerm)
      val config  = index.pgConfig.get.copy(user = user, password = password, keywordSearch = anyTerm)
      val opened  = PgSearchIndex(config).fold(e => fail(e.formatted), identity)
      openIndexes += opened
      opened
    }
    def search(searched: PgSearchIndex): Unit =
      searched
        .keywordQuery(outsiderAuth, CollectionPattern.Exact(open), "common number7", 3, None)
        .fold(e => fail(e.formatted), _.head.content shouldBe "common number7")

    execute(s"CREATE ROLE $role LOGIN PASSWORD 'reader'")
    try {
      execute(s"GRANT SELECT, INSERT, UPDATE, DELETE ON $vectors, llm4s_collections, llm4s_principals TO $role")
      val reader = openAs(role, Secret("reader"))
      val owner  = openAs(pgUser, pgPassword)
      withClue("not analysed yet, which ANALYZE does help: ")(warnings { search(reader); search(owner) } shouldBe empty)

      execute(s"ANALYZE $vectors")
      warnings(search(owner)) shouldBe empty
      val warned = warnings { search(reader); search(reader) }
      warned should have size 1
      warned.head should (include(vectors).and(include("role that owns the table")))
    } finally {
      openIndexes.filter(_.pgConfig.exists(_.user == role)).foreach(_.close())
      execute(s"DROP OWNED BY $role")
      execute(s"DROP ROLE $role")
    }
  }

  it should "be served by the full-text index initializeSchema creates" in {
    val url          = requirePg()
    val (_, vectors) = newIndex(url, "ftsidx")
    val indexDefinitions =
      Using.resource(connect(url)) { conn =>
        Using.resource(conn.prepareStatement("SELECT indexdef FROM pg_indexes WHERE tablename = ?")) { stmt =>
          stmt.setString(1, vectors)
          Using.resource(stmt.executeQuery())(rs =>
            Iterator.continually(rs).takeWhile(_.next()).map(_.getString(1)).toList
          )
        }
      }
    indexDefinitions.exists(d => d.contains("gin") && d.contains("to_tsvector")) shouldBe true
  }

  "RAG.queryWithPermissions on a PgSearchIndex" should "fuse keyword and vector results under RRF" in {
    val url        = requirePg()
    val (index, _) = newIndex(url, "fusion")
    val open       = collection(index, "fusion-open")
    val pipeline   = rag(index)
    try {
      pipeline.ingestWithPermissions(open, "apple", "An apple a day.").isRight shouldBe true
      pipeline.ingestWithPermissions(open, "banana", "A ripe banana.").isRight shouldBe true

      // Every chunk embeds the same, so only the keyword channel tells them apart
      val results = pipeline
        .queryWithPermissions(outsiderAuth, CollectionPattern.All, "banana")
        .fold(e => fail(e.formatted), identity)
      results.head.metadata.get("docId") shouldBe Some("banana")
      results.head.keywordScore shouldBe defined
      results.head.vectorScore shouldBe defined
    } finally pipeline.close()
  }

  it should "search keywords only under keywordOnly, still filtered by permission" in {
    val url        = requirePg()
    val (index, _) = newIndex(url, "kwonly")
    val restricted = collection(index, "kwonly-restricted", Set(user1))
    val pipeline   = rag(index, _.keywordOnly)
    try {
      pipeline.ingestWithPermissions(restricted, "secret", "Merger plans.").isRight shouldBe true
      pipeline.queryWithPermissions(outsiderAuth, CollectionPattern.All, "merger") shouldBe Right(Seq.empty)
      pipeline
        .queryWithPermissions(user1Auth, CollectionPattern.All, "merger")
        .map(_.flatMap(_.metadata.get("docId"))) shouldBe Right(Seq("secret"))
    } finally pipeline.close()
  }

  "Plain query and clear on a RAG with a PgSearchIndex" should "be refused, returning and deleting nothing" in {
    val url              = requirePg()
    val (index, vectors) = newIndex(url, "plainquery")
    val restricted       = collection(index, "plainquery-restricted", Set(user1))
    val pipeline         = rag(index)
    try {
      pipeline.ingestWithPermissions(restricted, "secret", "Merger plans.").isRight shouldBe true

      // The plain search would read this table with no permission filter
      pipeline.query("merger").left.toOption.get shouldBe a[ConfigurationError]
      pipeline.clear().left.toOption.get shouldBe a[ConfigurationError]
      count(url, vectors, "metadata->>'docId' = 'secret'") shouldBe 1L

      pipeline.queryWithPermissions(outsiderAuth, CollectionPattern.All, "merger") shouldBe Right(Seq.empty)
    } finally pipeline.close()
  }

  "ingestChunksWithPermissions on a PgSearchIndex" should "return the ids a query reports and keep each chunk's metadata" in {
    val url        = requirePg()
    val (index, _) = newIndex(url, "prechunked")
    val open       = collection(index, "prechunked-open")
    val pipeline   = rag(index)
    try {
      val chunks = Seq(
        DocumentChunk("Widgets are assembled first.", 0, ChunkMetadata(headings = Seq("Guide", "Widgets"))),
        DocumentChunk("val w = Widget()", 1, ChunkMetadata.empty.asCodeBlock(Some("scala")))
      )
      val indexed =
        pipeline.ingestChunksWithPermissions(open, "doc-1", chunks).fold(e => fail(e.formatted), identity)
      indexed.map(_.index) shouldBe Seq(0, 1)
      indexed.map(_.id).zipWithIndex.foreach { case (id, i) => id should endWith(s"-doc-1-chunk-$i") }

      val results = pipeline
        .queryWithPermissions(UserAuthorization.Admin, CollectionPattern.All, "widgets")
        .fold(e => fail(e.formatted), identity)
      results.map(_.id).toSet shouldBe indexed.map(_.id).toSet
      indexed.zip(chunks).foreach { case (stored, chunk) =>
        ChunkMetadata.fromRecordMetadata(results.find(_.id == stored.id).get.metadata) shouldBe chunk.metadata
      }
    } finally pipeline.close()
  }

  "moveChunksWithPermissions on a PgSearchIndex" should "leave the document only in the new collection" in {
    val url        = requirePg()
    val (index, _) = newIndex(url, "movechunks")
    val from       = collection(index, "movechunks-from")
    val to         = collection(index, "movechunks-to")
    val pipeline   = rag(index)
    try {
      val old = DocumentChunk.fromTexts(Seq("Widgets, first version.", "More widgets."))
      pipeline.ingestChunksWithPermissions(from, "doc-1", old).map(_.size) shouldBe Right(2)
      val moved = pipeline
        .moveChunksWithPermissions(to, "doc-1", DocumentChunk.fromTexts(Seq("Widgets, second version.")))
        .fold(e => fail(e.formatted), identity)

      def ids(pattern: CollectionPattern) =
        pipeline.queryWithPermissions(UserAuthorization.Admin, pattern, "widgets").map(_.map(_.id))
      ids(CollectionPattern.Exact(from)) shouldBe Right(Seq.empty)
      ids(CollectionPattern.All) shouldBe Right(moved.map(_.id))
    } finally pipeline.close()
  }
}
