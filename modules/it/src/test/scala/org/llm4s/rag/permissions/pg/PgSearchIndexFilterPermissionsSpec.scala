package org.llm4s.rag.permissions.pg

import org.llm4s.it.Tier
import org.llm4s.it.tags.Docker
import org.llm4s.rag.permissions._
import org.llm4s.security.Secret
import org.llm4s.vectorstore.MetadataFilter
import org.llm4s.vectorstore.MetadataFilter._
import org.llm4s.vectorstore.testkit.MetadataFilterMatrix
import org.llm4s.vectorstore.testkit.MetadataFilterMatrix.Case
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * A caller's metadata filter never widens what the caller may read (#4284, B3).
 *
 * `PgSearchIndex` ANDs the filter with the permission rules, which are the `collection_id` and `readable_by` columns,
 * not metadata. This runs every filter of [[MetadataFilterMatrix]], and some written to get out, as each kind of
 * caller, on the vector and the keyword path, against a real database. A query must return exactly the documents that
 * the caller may read and the filter selects.
 *
 * Under a per-run public root `R`:
 *  - `R/docs`, a public leaf: one document for each record of the matrix, readable by everyone, by `alice` only or by
 *    `bob` only, in turn
 *  - `R/locked`, a leaf restricted to the `secret` group: a twin `locked-<id>` of each record
 *
 * To run:
 *   export PGVECTOR_TEST_URL=jdbc:postgresql://localhost:5432/postgres
 *   sbt "it/testOnly org.llm4s.rag.permissions.pg.PgSearchIndexFilterPermissionsSpec"
 */
@Docker
class PgSearchIndexFilterPermissionsSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll {

  private val pgUrl      = sys.env.get("PGVECTOR_TEST_URL")
  private val pgUser     = sys.env.getOrElse("PGVECTOR_USER", "postgres")
  private val pgPassword = Secret(sys.env.getOrElse("PGVECTOR_PASSWORD", "postgres"))

  private val tableName                          = s"test_filter_permission_vectors_${System.currentTimeMillis()}"
  private var searchIndex: Option[PgSearchIndex] = None

  private val root                             = PgSuiteCleanup.runRoot("filter-permissions")
  private def under(p: String): CollectionPath = CollectionPath.unsafe(s"${root.value}/$p")

  private val vector = Array(0.1f, 0.2f, 0.3f)
  private val topK   = 500

  final private case class Who(alice: PrincipalId, bob: PrincipalId, secret: PrincipalId)
  private var who: Option[Who] = None

  /** Who may read `id` of `R/docs`: everyone (empty), `alice` or `bob`, by its place in the matrix. */
  private val readers: Map[String, Int] =
    MetadataFilterMatrix.records.map(_._1).zipWithIndex.toMap.view.mapValues(_ % 3).toMap

  override def beforeAll(): Unit = {
    super.beforeAll()
    pgUrl.foreach { url =>
      PgSearchIndex.fromJdbcUrl(url, pgUser, pgPassword, tableName).foreach { index =>
        PgSuiteCleanup.dropOwnTables(url, pgUser, pgPassword, Seq(tableName))
        val built = for {
          _      <- index.initializeSchema()
          alice  <- index.principals.getOrCreate(ExternalPrincipal.User(s"${root.value}-alice"))
          bob    <- index.principals.getOrCreate(ExternalPrincipal.User(s"${root.value}-bob"))
          secret <- index.principals.getOrCreate(ExternalPrincipal.Group(s"${root.value}-secret"))
          store = index.collections
          _ <- store.create(CollectionConfig.publicParent(root))
          _ <- store.create(CollectionConfig.publicLeaf(under("docs")))
          _ <- store.create(CollectionConfig.restrictedLeaf(under("locked"), Set(secret)))
          _ <- MetadataFilterMatrix.records.foldLeft[org.llm4s.types.Result[Unit]](Right(())) {
            case (acc, (id, metadata)) =>
              val readableBy = readers(id) match {
                case 1 => Set(alice)
                case 2 => Set(bob)
                case _ => Set.empty[PrincipalId]
              }
              for {
                _ <- acc
                _ <- index.ingest(under("docs"), id, chunk(id), metadata, readableBy)
                _ <- index.ingest(under("locked"), s"locked-$id", chunk(s"locked-$id"), metadata, Set.empty)
              } yield ()
          }
        } yield Who(alice, bob, secret)
        built match {
          case Right(made) =>
            searchIndex = Some(index)
            who = Some(made)
          case Left(e) => println(s"Failed to build the fixture: ${e.message}")
        }
      }
    }
  }

  override def afterAll(): Unit = {
    for {
      index <- searchIndex
      url   <- pgUrl
    } PgSuiteCleanup.removeOwn(index, root, url, pgUser, pgPassword, Seq(tableName))
    searchIndex.foreach(_.close())
    super.afterAll()
  }

  private def chunk(docId: String) = Seq(ChunkWithEmbedding(s"matrix text of $docId", vector, 0))

  private def index(): PgSearchIndex = {
    Tier.require(searchIndex.isDefined && who.isDefined, "PostgreSQL with pgvector not available")
    searchIndex.get
  }

  private def everything = CollectionPattern.AllDescendants(root)

  /** Filters written to widen a query: a tautology, a key that names a permission column, a quote in a value. */
  private val hostile: Seq[Case] = {
    val all = MetadataFilterMatrix.allIds
    Seq(
      Case(Or(All, Equals("readable_by", "1")), all),
      Case(Or(Not(All), All), all),
      Case(Not(Not(All)), all),
      Case(Not(Equals("readable_by", "9")), all),
      Case(Not(Equals("collection_id", "1")), all),
      Case(Not(In("readable_by", Set("0", "1", "2"))), all),
      Case(Or(HasKey("readable_by"), Not(HasKey("readable_by"))), all),
      Case(Equals("readable_by", "1"), Set.empty),
      Case(HasKey("collection_id"), Set.empty),
      Case(Equals("'; DROP TABLE x; --", "x"), Set.empty),
      Case(Equals("lang", "en' OR '1'='1"), Set.empty),
      Case(Contains("lang", "%"), Set.empty),
      Case(In("lang", Set("x", "') OR TRUE --")), Set.empty)
    )
  }

  private def cases: Seq[Case] =
    MetadataFilterMatrix.cases ++ MetadataFilterMatrix.rangeCases ++ MetadataFilterMatrix.timeCases ++
      MetadataFilterMatrix.integerCases ++ hostile

  /** The documents `auth` finds by the vector path and by the keyword path under `filter`. */
  private def found(auth: UserAuthorization, filter: Option[MetadataFilter]): (Set[String], Set[String]) = {
    val byVector =
      index()
        .query(auth, everything, vector, topK, filter)
        .fold(e => fail(e.message), _.flatMap(_.record.metadata.get("docId")))
    val byKeyword =
      index()
        .keywordQuery(auth, everything, "matrix", topK, filter)
        .fold(e => fail(e.message), _.flatMap(_.metadata.get("docId")))
    (byVector.toSet, byKeyword.toSet)
  }

  /** What `auth` may read, by the records it may read in `R/docs` and the twins in `R/locked` it may reach. */
  private def mayRead(auth: UserAuthorization, secret: PrincipalId, alice: PrincipalId, bob: PrincipalId)(
    ids: Set[String]
  ): Set[String] = {
    val docs = ids.filter { id =>
      auth.isAdmin || readers(id) == 0 || (readers(id) == 1 && auth.principalIds.contains(alice)) ||
      (readers(id) == 2 && auth.principalIds.contains(bob))
    }
    val locked = if (auth.isAdmin || auth.principalIds.contains(secret)) ids.map(id => s"locked-$id") else Set.empty
    docs ++ locked
  }

  private def check(label: String, auth: Who => UserAuthorization): Unit =
    s"A filter, for $label" should "return the documents it may read that the filter selects, and no others" in {
      val _          = index() // first: without a database the test is cancelled, as in the other suites
      val w          = who.getOrElse(fail("no fixture"))
      val principal  = auth(w)
      val readable   = mayRead(principal, w.secret, w.alice, w.bob) _
      val unfiltered = found(principal, None)
      withClue("without a filter, the vector and keyword paths read the same documents: ")(
        unfiltered._1 shouldBe unfiltered._2
      )
      unfiltered._1 shouldBe readable(MetadataFilterMatrix.allIds)

      cases.foreach { c =>
        withClue(s"filter ${c.filter}: ") {
          val (byVector, byKeyword) = found(principal, Some(c.filter))
          byVector shouldBe readable(c.expected)
          byKeyword shouldBe readable(c.expected)
        }
      }
    }

  check("an anonymous caller", _ => UserAuthorization.Anonymous)
  check("alice", w => UserAuthorization(Set(w.alice)))
  check("bob", w => UserAuthorization(Set(w.bob)))
  check("a member of the secret group", w => UserAuthorization(Set(w.secret)))
  check("an admin", _ => UserAuthorization.Admin)
}
