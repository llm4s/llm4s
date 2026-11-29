package org.llm4s.rag.permissions.pg

import org.llm4s.it.Tier
import org.llm4s.it.tags.Docker
import org.llm4s.rag.permissions._
import org.llm4s.security.Secret
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * The access-control SQL against Postgres (#3016): one fixed hierarchy, a table of principal x pattern x the
 * documents it may see, checked on the vector and the keyword path alike, then again after `updatePermissions`.
 *
 * The hierarchy, under a per-run public root `R`:
 *  - `R/pub`, a public leaf: `p1`
 *  - `R/team` (restricted to `team`) / `R/team/eng` (restricted to `eng`): `e1`, and `e2`, readable by `alice` only
 *  - `R/open`, a public parent / `R/open/secret`, a restricted leaf (`secret`): `s1`
 *
 * `alice` is in `team` and `eng`, `bob` in `team`, `carol` in `secret`.
 *
 * To run:
 *   export PGVECTOR_TEST_URL=jdbc:postgresql://localhost:5432/postgres
 *   sbt "it/testOnly org.llm4s.rag.permissions.pg.PgAccessMatrixSpec"
 */
@Docker
class PgAccessMatrixSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll {

  private val pgUrl      = sys.env.get("PGVECTOR_TEST_URL")
  private val pgUser     = sys.env.getOrElse("PGVECTOR_USER", "postgres")
  private val pgPassword = Secret(sys.env.getOrElse("PGVECTOR_PASSWORD", "postgres"))

  private val tableName                          = "test_access_matrix_vectors"
  private var searchIndex: Option[PgSearchIndex] = None

  private val root                             = PgSuiteCleanup.runRoot("access-matrix")
  private def under(p: String): CollectionPath = CollectionPath.unsafe(s"${root.value}/$p")

  private val vector = Array(0.1f, 0.2f, 0.3f)

  final private case class Principals(alice: UserAuthorization, bob: UserAuthorization, carol: UserAuthorization)
  private var principals: Option[(Principals, PrincipalId, PrincipalId)] = None

  override def beforeAll(): Unit = {
    super.beforeAll()
    pgUrl.foreach { url =>
      PgSearchIndex.fromJdbcUrl(url, pgUser, pgPassword, tableName).foreach { index =>
        PgSuiteCleanup.dropOwnTables(url, pgUser, pgPassword, Seq(tableName))
        val built = for {
          _      <- index.initializeSchema()
          p      <- index.principals.getOrCreate(ExternalPrincipal.User(s"${root.value}-alice"))
          b      <- index.principals.getOrCreate(ExternalPrincipal.User(s"${root.value}-bob"))
          c      <- index.principals.getOrCreate(ExternalPrincipal.User(s"${root.value}-carol"))
          team   <- index.principals.getOrCreate(ExternalPrincipal.Group(s"${root.value}-team"))
          eng    <- index.principals.getOrCreate(ExternalPrincipal.Group(s"${root.value}-eng"))
          secret <- index.principals.getOrCreate(ExternalPrincipal.Group(s"${root.value}-secret"))
          store = index.collections
          _ <- store.create(CollectionConfig.publicParent(root))
          _ <- store.create(CollectionConfig.publicLeaf(under("pub")))
          _ <- store.create(CollectionConfig.restrictedParent(under("team"), Set(team)))
          _ <- store.create(CollectionConfig.restrictedLeaf(under("team/eng"), Set(eng)))
          _ <- store.create(CollectionConfig.publicParent(under("open")))
          _ <- store.create(CollectionConfig.restrictedLeaf(under("open/secret"), Set(secret)))
          _ <- ingest(index, under("pub"), "p1")
          _ <- ingest(index, under("team/eng"), "e1")
          _ <- ingest(index, under("team/eng"), "e2", readableBy = Set(p))
          _ <- ingest(index, under("open/secret"), "s1")
        } yield (
          Principals(
            UserAuthorization(Set(p, team, eng)),
            UserAuthorization(Set(b, team)),
            UserAuthorization(Set(c, secret))
          ),
          team,
          secret
        )
        built match {
          case Right(made) =>
            searchIndex = Some(index)
            principals = Some(made)
          case Left(e) => println(s"Failed to build the hierarchy: ${e.message}")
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

  private def ingest(
    index: PgSearchIndex,
    path: CollectionPath,
    docId: String,
    readableBy: Set[PrincipalId] = Set.empty
  ) =
    index.ingest(path, docId, Seq(ChunkWithEmbedding(s"matrix text of $docId", vector, 0)), Map.empty, readableBy)

  private def index(): PgSearchIndex = {
    Tier.require(searchIndex.isDefined && principals.isDefined, "PostgreSQL with pgvector not available")
    searchIndex.get
  }

  private def who: Principals = principals.get._1

  /** The documents `auth` finds through `pattern`, by the vector and by the keyword path: they must agree. */
  private def visible(auth: UserAuthorization, pattern: CollectionPattern): Set[String] = {
    val byVector =
      index().query(auth, pattern, vector, 50).fold(e => fail(e.message), _.flatMap(_.record.metadata.get("docId")))
    val byKeyword =
      index()
        .keywordQuery(auth, pattern, "matrix", 50)
        .fold(e => fail(e.message), _.flatMap(_.metadata.get("docId")))
    withClue(s"vector and keyword paths disagree for $pattern: ")(byVector.toSet shouldBe byKeyword.toSet)
    byVector.toSet
  }

  private def everything = CollectionPattern.AllDescendants(root)

  "The access matrix" should "give each principal exactly its documents, under every pattern" in {
    index()
    val table: Seq[(String, UserAuthorization, CollectionPattern, Set[String])] = Seq(
      ("anonymous", UserAuthorization.Anonymous, everything, Set("p1")),
      ("alice", who.alice, everything, Set("p1", "e1", "e2")),
      // bob is in team, not eng: e1 is closed to him, as e2 is (readable by alice only)
      ("bob", who.bob, everything, Set("p1")),
      ("carol", who.carol, everything, Set("p1", "s1")),
      ("admin", UserAuthorization.Admin, everything, Set("p1", "e1", "e2", "s1")),
      ("alice", who.alice, CollectionPattern.Exact(under("team/eng")), Set("e1", "e2")),
      ("bob", who.bob, CollectionPattern.Exact(under("team/eng")), Set.empty),
      ("anonymous", UserAuthorization.Anonymous, CollectionPattern.ImmediateChildren(under("open")), Set.empty),
      ("carol", who.carol, CollectionPattern.ImmediateChildren(under("open")), Set("s1")),
      ("carol", who.carol, CollectionPattern.ImmediateChildren(root), Set("p1")),
      ("alice", who.alice, CollectionPattern.AllDescendants(under("team")), Set("e1", "e2"))
    )
    table.foreach { case (name, auth, pattern, expected) =>
      withClue(s"$name via $pattern: ")(visible(auth, pattern) shouldBe expected)
    }
  }

  it should "agree with canQuery for each restricted leaf" in {
    index()
    val store = index().collections
    store.canQuery(under("team/eng"), who.alice) shouldBe Right(true)
    store.canQuery(under("team/eng"), who.bob) shouldBe Right(false)
    store.canQuery(under("open/secret"), who.carol) shouldBe Right(true)
    store.canQuery(under("open/secret"), UserAuthorization.Anonymous) shouldBe Right(false)
  }

  it should "follow updatePermissions on the next query" in {
    index()
    val (_, team, secret) = principals.get
    index().collections.updateVisibility(under("open/secret"), Visibility.restrictedTo(team)).isRight shouldBe true
    visible(who.bob, CollectionPattern.Exact(under("open/secret"))) shouldBe Set("s1")
    visible(who.carol, CollectionPattern.Exact(under("open/secret"))) shouldBe Set.empty
    index().collections.updateVisibility(under("open/secret"), Visibility.restrictedTo(secret)).isRight shouldBe true
    visible(who.carol, CollectionPattern.Exact(under("open/secret"))) shouldBe Set("s1")
  }

  it should "refuse to delete a collection that holds documents, and leave them searchable" in {
    index()
    index().collections.delete(under("pub")).isLeft shouldBe true
    visible(UserAuthorization.Anonymous, CollectionPattern.Exact(under("pub"))) shouldBe Set("p1")
  }
}
