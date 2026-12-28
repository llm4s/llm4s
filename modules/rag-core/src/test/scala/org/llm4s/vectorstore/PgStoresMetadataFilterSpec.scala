package org.llm4s.vectorstore

import org.llm4s.error.{ ProcessingError, ValidationError }
import org.llm4s.rag.permissions.{ CollectionPath, CollectionPattern, UserAuthorization }
import org.llm4s.rag.permissions.pg.PgSearchIndex
import org.llm4s.types.Result
import org.llm4s.vectorstore.MetadataFilter._
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.time.Instant

/**
 * Every Postgres store sends the [[PgMetadataFilterSql]] condition for a filter and binds its parameters (#2996),
 * checked over a scripted JDBC connection; the `@Docker` contract suites and `PgMetadataFilterParitySpec` in
 * `modules/it` run it against Postgres.
 */
class PgStoresMetadataFilterSpec extends AnyWordSpec with Matchers {

  private val filter       = And(Not(Equals("lang", "en")), Or(HasKey("type"), Contains("path", "a_b")))
  private val (cond, args) = PgMetadataFilterSql(filter)

  /** The recorded statement that carries the filter, and its parameters from `from` on. */
  private def sentFilter(db: ScriptedDb, from: Int): Seq[Any] = {
    val (_, params) = db.writes.find(_._1.contains(cond)).getOrElse(fail(s"no statement contains $cond"))
    (from until from + args.size).map(params)
  }

  "PgVectorStore" should {
    "send and bind the shared filter condition in list" in {
      val db    = new ScriptedDb(_ => Seq.empty)
      val store = PgVectorStore(db.dataSource, "vectors").toOption.get
      store.list(filter = Some(filter)) shouldBe Right(Seq.empty)
      sentFilter(db, 1) shouldBe args
    }
  }

  "PgKeywordIndex" should {
    "send and bind the shared filter condition in search, after the query text" in {
      val db    = new ScriptedDb(_ => Seq.empty)
      val index = PgKeywordIndex(db.dataSource, "documents").toOption.get
      index.search("words", 5, Some(filter)) shouldBe Right(Seq.empty)
      sentFilter(db, 2) shouldBe args
    }
  }

  "PgSearchIndex" should {
    val collection = Map("id" -> 7, "path" -> "docs", "parent_path" -> null, "is_leaf" -> true, "metadata" -> "{}")
    def rows(sql: String): Seq[Map[String, Any]] = if (sql.contains("llm4s_collections")) Seq(collection) else Nil

    "send and bind the shared filter condition in query, after the collection ids" in {
      val db    = new ScriptedDb(rows)
      val index = PgSearchIndex.fromDataSource(db.dataSource).toOption.get
      val docs  = CollectionPattern.Exact(CollectionPath.unsafe("docs"))
      index.query(UserAuthorization.Admin, docs, Array(0.1f), 5, Some(filter)) shouldBe Right(Seq.empty)
      // 1: the query vector, 2: collection id 7
      sentFilter(db, 3) shouldBe args
    }

    "add no condition without a filter" in {
      val db    = new ScriptedDb(rows)
      val index = PgSearchIndex.fromDataSource(db.dataSource).toOption.get
      val docs  = CollectionPattern.Exact(CollectionPath.unsafe("docs"))
      index.keywordQuery(UserAuthorization.Admin, docs, "words", 5, None) shouldBe Right(Seq.empty)
      db.writes.exists(_._1.contains("metadata->>")) shouldBe false
    }
  }

  /** Every search and every other method that takes a filter, on the three stores over a server of `version`. */
  private def filtered(
    version: Int,
    fails: String => Boolean = _ => false
  ): Seq[(String, ScriptedDb, MetadataFilter => Result[Any])] = {
    val collection = Map("id" -> 7, "path" -> "docs", "parent_path" -> null, "is_leaf" -> true, "metadata" -> "{}")
    val docs       = CollectionPattern.Exact(CollectionPath.unsafe("docs"))
    def db =
      new ScriptedDb(
        sql => if (sql.contains("llm4s_collections")) Seq(collection) else Nil,
        fails,
        serverVersion = version
      )
    val (vectors, keywords, permissions) = (db, db, db)
    val store                            = PgVectorStore(vectors.dataSource, "vectors").toOption.get
    val index                            = PgKeywordIndex(keywords.dataSource, "documents").toOption.get
    val search                           = PgSearchIndex.fromDataSource(permissions.dataSource).toOption.get
    Seq(
      ("PgVectorStore.search", vectors, f => store.search(Array(0.1f), 5, Some(f))),
      ("PgVectorStore.list", vectors, f => store.list(filter = Some(f))),
      ("PgVectorStore.deleteByFilter", vectors, f => store.deleteByFilter(f)),
      ("PgKeywordIndex.search", keywords, f => index.search("words", 5, Some(f))),
      ("PgKeywordIndex.searchWithHighlights", keywords, f => index.searchWithHighlights("words", 5, filter = Some(f))),
      ("PgSearchIndex.query", permissions, f => search.query(UserAuthorization.Admin, docs, Array(0.1f), 5, Some(f))),
      (
        "PgSearchIndex.keywordQuery",
        permissions,
        f => search.keywordQuery(UserAuthorization.Admin, docs, "words", 5, Some(f))
      ),
      ("PgVectorStore.count", vectors, f => store.count(Some(f)))
    )
  }

  private val time = MetadataFilter.after("at", Instant.EPOCH)

  "A filtered query that fails in the database" should {
    "be a ProcessingError with the database's message, from every method" in {
      filtered(16, fails = _.contains("metadata->>")).foreach { case (method, _, run) =>
        withClue(method) {
          Seq[MetadataFilter](Equals("lang", "en"), time).foreach { f =>
            run(f) match {
              case Left(e: ProcessingError) => e.message should include("scripted failure")
              case other                    => fail(s"expected a ProcessingError, got $other")
            }
          }
        }
      }
    }
  }

  "A time filter on PostgreSQL 15" should {
    "be refused by every method with the version it needs, and never sent" in {
      filtered(15).foreach { case (method, db, run) =>
        withClue(method) {
          Seq[MetadataFilter](time, Not(time), And(Equals("lang", "en"), Or(All, time))).foreach { f =>
            run(f) match {
              case Left(e: ValidationError) =>
                e.field shouldBe "filter"
                e.message should include("PostgreSQL 16")
                e.message should include("15.4")
              case other => fail(s"expected a ValidationError, got $other")
            }
          }
          db.statements.filter(_.contains("metadata->>")) shouldBe empty
        }
      }
    }

    "not stop any other filter" in {
      // count reads a row, which the scripted server does not have
      filtered(15).init.foreach { case (method, db, run) =>
        withClue(method) {
          run(MetadataFilter.between("rank", 1, 5)).isRight shouldBe true
          run(CompareInteger("rank", Comparison.Gte, 5)).isRight shouldBe true
          db.statements.exists(_.contains("metadata->>")) shouldBe true
        }
      }
    }
  }

  "A list filter" should {
    val lists = Seq[MetadataFilter](ContainsAny("tags", Set("scala")), ContainsAll("tags", Set("scala")))

    "be refused on PostgreSQL 15 by every method with the version it needs, and never sent" in {
      filtered(15).foreach { case (method, db, run) =>
        lists.flatMap(f => Seq(f, Not(f), And(Equals("lang", "en"), Or(All, f)))).foreach { f =>
          withClue(s"$method $f") {
            run(f) match {
              case Left(e: ValidationError) =>
                e.field shouldBe "filter"
                e.message should include("ContainsAny")
                e.message should include("PostgreSQL 16")
                e.message should include("15.4")
              case other => fail(s"expected a ValidationError, got $other")
            }
          }
        }
        withClue(method)(db.statements.filter(_.contains("metadata->>")) shouldBe empty)
      }
    }

    "be sent by every method on PostgreSQL 16 or later" in {
      for {
        version           <- Seq(16, 18)
        f                 <- lists
        (method, db, run) <- filtered(version).init
      } withClue(s"$method on $version, $f") {
        run(f).isRight shouldBe true
        db.statements.exists(_.contains("jsonb_exists_a")) shouldBe true
        db.writes.exists(_._2.values.exists(_ == "scala")) shouldBe true
      }
    }
  }

  "An integer filter" should {
    "be sent by every method, on any version" in {
      Seq(13, 15, 16, 18).foreach { version =>
        filtered(version).init.foreach { case (method, db, run) =>
          withClue(s"$method on $version") {
            run(CompareInteger("rank", Comparison.Gte, Long.MaxValue)).isRight shouldBe true
            db.statements.exists(_.contains("AS numeric) BETWEEN")) shouldBe true
            db.writes.exists(_._2.values.exists(_ == "9223372036854775807")) shouldBe true
          }
        }
      }
    }
  }

  "A time filter on PostgreSQL 16 or later" should {
    "be sent by every method" in {
      Seq(16, 18).foreach { version =>
        filtered(version).init.foreach { case (method, db, run) =>
          withClue(s"$method on $version") {
            run(time).isRight shouldBe true
            db.statements.exists(_.contains("pg_input_is_valid")) shouldBe true
          }
        }
      }
    }
  }
}
