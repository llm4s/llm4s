package org.llm4s.vectorstore

import org.llm4s.it.Tier
import org.llm4s.it.tags.Docker
import org.llm4s.rag.permissions.{ ChunkWithEmbedding, CollectionConfig, CollectionPattern, PrincipalId }
import org.llm4s.rag.permissions.UserAuthorization
import org.llm4s.rag.permissions.pg.{ PgSearchIndex, PgSuiteCleanup }
import org.llm4s.security.Secret
import org.llm4s.types.Result
import org.llm4s.vectorstore.testkit.MetadataFilterMatrix
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.sql.DriverManager
import scala.util.Using

/**
 * `PgSearchIndex` selects the records [[MetadataFilterMatrix]] states for every filter (#2996), in `query` for an admin
 * and for an anonymous reader, and in `keywordQuery`: `HasKey` runs, `Not` keeps a record that lacks the key,
 * `Contains` is a literal substring test, and an empty `In` or `Not(All)` matches nothing. The range filters (`Gt`,
 * `Gte`, `Lt`, `Lte`) select by number, and a value that is not a number is never selected; `CompareTime` and
 * `CompareInteger` select by time and by integer in the same way (#4284). Neither shows a reader a document it may not
 * read. `PgVectorStore` and `PgKeywordIndex` run the same matrix in their contract suites,
 * [[PgVectorStoreContractSpec]] and [[PgKeywordIndexContractSpec]].
 *
 * To run:
 *   export PGVECTOR_TEST_URL=jdbc:postgresql://localhost:5432/postgres
 *   export PGVECTOR_TEST_PASSWORD=postgres
 *   sbt "it/testOnly org.llm4s.vectorstore.PgMetadataFilterParitySpec"
 */
@Docker
class PgMetadataFilterParitySpec extends AnyWordSpec with Matchers {

  private val testUrl  = sys.env.get("PGVECTOR_TEST_URL")
  private val user     = sys.env.getOrElse("PGVECTOR_TEST_USER", "postgres")
  private val password = Secret(sys.env.getOrElse("PGVECTOR_TEST_PASSWORD", ""))
  private val suffix   = System.currentTimeMillis()

  private def requirePg(): Unit = Tier.require(testUrl.isDefined, "PGVECTOR_TEST_URL not set")

  private val typedCases =
    MetadataFilterMatrix.timeCases ++ MetadataFilterMatrix.integerCases ++ MetadataFilterMatrix.listCases

  private def checkAll(select: MetadataFilter => Result[Set[String]]): Unit =
    (MetadataFilterMatrix.cases ++ MetadataFilterMatrix.rangeCases ++ typedCases)
      .foreach(c => withClue(c.filter)(select(c.filter) shouldBe Right(c.expected)))

  "PgSearchIndex" should {
    "select the records the filter matrix states in query and keywordQuery" in {
      requirePg()
      val table = s"filter_parity_s_$suffix"
      val index = PgSearchIndex.fromJdbcUrl(testUrl.get, user, password, table).toOption.get
      // A root of its own, never dropSchema(): the collection and principal tables are shared with other suites.
      val root = PgSuiteCleanup.runRoot("filter-parity")
      try {
        index.initializeSchema() shouldBe Right(())
        val path = root.child("leaf").toOption.get
        index.collections.create(CollectionConfig.publicParent(root)).isRight shouldBe true
        index.collections.create(CollectionConfig.publicLeaf(path)).isRight shouldBe true
        MetadataFilterMatrix.records.foreach { case (id, m) =>
          index.ingest(path, id, Seq(ChunkWithEmbedding("common words", Array(1.0f, 0.0f), 0)), m, Set.empty) shouldBe
            a[Right[?, ?]]
        }
        val pattern                              = CollectionPattern.Exact(path)
        def docIds(ms: Seq[Map[String, String]]) = ms.flatMap(_.get("docId")).toSet
        checkAll { f =>
          index
            .query(UserAuthorization.Admin, pattern, Array(1.0f, 0.0f), 10, Some(f))
            .map(r => docIds(r.map(_.record.metadata)))
        }
        checkAll { f =>
          index
            .query(UserAuthorization.Anonymous, pattern, Array(1.0f, 0.0f), 10, Some(f))
            .map(r => docIds(r.map(_.record.metadata)))
        }
        checkAll(f =>
          index
            .keywordQuery(UserAuthorization.Admin, pattern, "common", 10, Some(f))
            .map(r => docIds(r.map(_.metadata)))
        )
      } finally {
        PgSuiteCleanup.removeOwn(index, root, testUrl.get, user, password, Seq(table))
        index.close()
      }
    }

    "show each reader only its own documents under every time, integer and list filter, in query and keywordQuery (#4284)" in {
      requirePg()
      val table = s"filter_readers_$suffix"
      val index = PgSearchIndex.fromJdbcUrl(testUrl.get, user, password, table).toOption.get
      val root  = PgSuiteCleanup.runRoot("filter-readers")
      try {
        index.initializeSchema() shouldBe Right(())
        val path = root.child("leaf").toOption.get
        index.collections.create(CollectionConfig.publicParent(root)).isRight shouldBe true
        index.collections.create(CollectionConfig.publicLeaf(path)).isRight shouldBe true
        // the matrix three times over: for Ann, for Ben, and for everyone
        val (ann, ben) = (PrincipalId.user(910001), PrincipalId.user(910002))
        val copies     = Seq("ann" -> Set(ann), "ben" -> Set(ben), "open" -> Set.empty[PrincipalId])
        for {
          (owner, readers) <- copies
          (id, m)          <- MetadataFilterMatrix.records
        } index.ingest(
          path,
          s"$owner-$id",
          Seq(ChunkWithEmbedding("common words", Array(1.0f, 0.0f), 0)),
          m,
          readers
        ) shouldBe a[Right[?, ?]]

        val pattern = CollectionPattern.Exact(path)
        val readers = Seq(
          UserAuthorization.forUser(ann) -> Set("ann", "open"),
          UserAuthorization.forUser(ben) -> Set("ben", "open"),
          UserAuthorization.Anonymous    -> Set("open"),
          UserAuthorization.Admin        -> Set("ann", "ben", "open")
        )
        for {
          (auth, owners) <- readers
          c              <- typedCases
          (f, expected) <- Seq(
            c.filter                     -> c.expected,
            MetadataFilter.Not(c.filter) -> MetadataFilterMatrix.allIds.diff(c.expected)
          )
        } withClue(s"$auth $f") {
          val allowed = for {
            owner <- owners
            id    <- expected
          } yield s"$owner-$id"
          def ids(metadata: Seq[Map[String, String]]) = metadata.flatMap(_.get("docId")).toSet
          index.query(auth, pattern, Array(1.0f, 0.0f), 20, Some(f)).map(r => ids(r.map(_.record.metadata))) shouldBe
            Right(allowed)
          index.keywordQuery(auth, pattern, "common", 20, Some(f)).map(r => ids(r.map(_.metadata))) shouldBe
            Right(allowed)
        }
      } finally {
        PgSuiteCleanup.removeOwn(index, root, testUrl.get, user, password, Seq(table))
        index.close()
      }
    }
  }

  "A list filter" should {
    "read long lists and refuse deep nesting, without failing the query (#4284)" in {
      requirePg()
      val table = s"filter_lists_$suffix"
      val store = PgVectorStore(testUrl.get, user, password, table).toOption.get
      try {
        val values = Map(
          "long"     -> (1 to 100000).map(i => s"\"tag$i\"").mkString("[", ",", "]"),
          "at limit" -> ("[" * 500 + "]" * 500),
          "deep"     -> ("[" * 200000 + "]" * 200000),
          "unclosed" -> "[" * 200000,
          "objects"  -> ("[" + "{\"a\":" * 200000),
          "no jsonb" -> "[\"tag1\",\"\\u0000\"]"
        )
        val records = values.map { case (id, v) => VectorRecord(id, Array(1f, 0f), None, Map("tags" -> v)) }.toSeq
        store.upsertBatch(records) shouldBe Right(())
        def ids(f: MetadataFilter) = store.list(filter = Some(f)).map(_.map(_.id).toSet)
        ids(MetadataFilter.ContainsAll("tags", Set.empty)) shouldBe Right(Set("long", "at limit"))
        ids(MetadataFilter.ContainsAll("tags", Set("tag1", "tag100000"))) shouldBe Right(Set("long"))
        ids(MetadataFilter.Not(MetadataFilter.ContainsAny("tags", Set("tag7")))) shouldBe Right(values.keySet - "long")
      } finally {
        store.close()
        PgSuiteCleanup.dropOwnTables(testUrl.get, user, password, Seq(table))
      }
    }

    "read a value of at most 10,000,000 characters, and not fail the query on a longer one (#4284)" in {
      requirePg()
      val table = s"filter_long_lists_$suffix"
      val store = PgVectorStore(testUrl.get, user, password, table).toOption.get
      // The server builds the values. `flat` has one bracket and 17 million elements, which `pg_input_is_valid` cannot
      // read: it fails with "invalid memory alloc request size". `rpad` counts characters, and an `é` takes two bytes.
      val list = "'[\"scala\",\"' || repeat('é', 1000) || '\"]'"
      val values = Map(
        "short"    -> list,
        "at limit" -> s"rpad($list, 10000000)",
        "over"     -> s"rpad($list, 10000001)",
        "flat"     -> "'[\"scala\",' || repeat('1,', 17000000) || '1]'"
      )
      try {
        store.upsertBatch(values.keys.map(VectorRecord(_, Array(1f, 0f), None, Map.empty)).toSeq) shouldBe Right(())
        Using.resource(DriverManager.getConnection(testUrl.get, user, password.reveal)) { connection =>
          Using.resource(connection.createStatement()) { statement =>
            values.foreach { case (id, value) =>
              statement.executeUpdate(
                s"UPDATE $table SET metadata = jsonb_build_object('tags', $value) WHERE id = '$id'"
              ) shouldBe 1
            }
          }
        }
        val any = MetadataFilter.ContainsAny("tags", Set("scala"))
        // `count`, not `list`, which would bring the long values here
        Seq(any, MetadataFilter.ContainsAll("tags", Set("scala")), MetadataFilter.ContainsAll("tags", Set.empty))
          .foreach { f =>
            withClue(f) {
              store.count(Some(f)) shouldBe Right(2L)
              store.count(Some(MetadataFilter.Not(f))) shouldBe Right(2L)
            }
          }
        store.deleteByFilter(MetadataFilter.Not(any)) shouldBe Right(2L)
        store.get("short").map(_.isDefined) shouldBe Right(true)
        store.get("at limit").map(_.isDefined) shouldBe Right(true)
      } finally {
        store.close()
        PgSuiteCleanup.dropOwnTables(testUrl.get, user, password, Seq(table))
      }
    }
  }

  "A time filter" should {
    "select the same records whatever the session's time zone and date style (#4284)" in {
      requirePg()
      val table      = s"filter_session_$suffix"
      val dataSource = new org.postgresql.ds.PGSimpleDataSource()
      dataSource.setURL(testUrl.get)
      dataSource.setUser(user)
      dataSource.setPassword(password.reveal)
      dataSource.setOptions("-c TimeZone=Asia/Kolkata -c DateStyle=SQL,DMY -c IntervalStyle=sql_standard")
      val store = PgVectorStore(dataSource, table).toOption.get
      try {
        val records = MetadataFilterMatrix.records.map { case (id, m) => VectorRecord(id, Array(1f, 0f), None, m) }
        store.upsertBatch(records) shouldBe Right(())
        MetadataFilterMatrix.timeCases.foreach(c =>
          withClue(c.filter)(store.list(filter = Some(c.filter)).map(_.map(_.id).toSet) shouldBe Right(c.expected))
        )
      } finally {
        store.close()
        PgSuiteCleanup.dropOwnTables(testUrl.get, user, password, Seq(table))
      }
    }
  }
}
