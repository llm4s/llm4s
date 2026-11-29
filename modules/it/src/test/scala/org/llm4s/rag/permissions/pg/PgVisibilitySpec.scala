package org.llm4s.rag.permissions.pg

import org.llm4s.error.ValidationError
import org.llm4s.it.Tier
import org.llm4s.it.tags.Docker
import org.llm4s.rag.permissions._
import org.llm4s.security.Secret
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * [[Visibility]] and the per-user reads against Postgres (#3350): a collection or document no one may read is hidden
 * from every non-admin and stored without a schema change; counts and listings for a user count only what it may
 * read; `findAccessible` hands a non-admin only its own principals.
 *
 * To run:
 *   export PGVECTOR_TEST_URL=jdbc:postgresql://localhost:5432/postgres
 *   sbt "it/testOnly org.llm4s.rag.permissions.pg.PgVisibilitySpec"
 */
@Docker
class PgVisibilitySpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll {

  private val pgUrl      = sys.env.get("PGVECTOR_TEST_URL")
  private val pgUser     = sys.env.getOrElse("PGVECTOR_USER", "postgres")
  private val pgPassword = Secret(sys.env.getOrElse("PGVECTOR_PASSWORD", "postgres"))

  private val tableName                          = "test_visibility_vectors"
  private var searchIndex: Option[PgSearchIndex] = None

  private val root                             = PgSuiteCleanup.runRoot("visibility")
  private def under(p: String): CollectionPath = CollectionPath.unsafe(s"${root.value}/$p")

  private val vector = Array(0.1f, 0.2f, 0.3f)

  override def beforeAll(): Unit = {
    super.beforeAll()
    pgUrl.foreach { url =>
      PgSearchIndex.fromJdbcUrl(url, pgUser, pgPassword, tableName).foreach { index =>
        PgSuiteCleanup.dropOwnTables(url, pgUser, pgPassword, Seq(tableName))
        index.initializeSchema().flatMap(_ => index.collections.create(CollectionConfig.publicParent(root))) match {
          case Right(_) => searchIndex = Some(index)
          case Left(e)  => println(s"Failed to initialize schema: ${e.message}")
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

  private def index(): PgSearchIndex = {
    Tier.require(searchIndex.isDefined, "PostgreSQL with pgvector not available")
    searchIndex.get
  }

  private def group(name: String): PrincipalId =
    index().principals.getOrCreate(ExternalPrincipal.Group(s"${root.value}-$name")).toOption.get

  private def ingest(path: CollectionPath, docId: String, readableBy: Visibility): Unit =
    index()
      .ingest(path, docId, Seq(ChunkWithEmbedding(s"text of $docId", vector, 0)), Map.empty, readableBy)
      .map(_.size) shouldBe Right(1)

  private def hits(auth: UserAuthorization, path: CollectionPath): Seq[String] =
    index().query(auth, CollectionPattern.Exact(path), vector, 10).toOption.get.map(_.record.metadata("docId"))

  "Visibility.Nobody" should "hide a collection from every non-admin, and store and read back as Nobody" in {
    val hr    = group("hr")
    val vault = under("vault")
    index().collections.create(CollectionConfig.leaf(vault, Visibility.Nobody)).map(_.visibility) shouldBe
      Right(Visibility.Nobody)
    ingest(vault, "secret", Visibility.Public)

    val member = UserAuthorization(Set(hr))
    hits(member, vault) shouldBe empty
    hits(UserAuthorization.Anonymous, vault) shouldBe empty
    hits(UserAuthorization.Admin, vault) shouldBe Seq("secret")
    // an authorization built around apply with the reserved id 0 still opens nothing: the SQL never binds it
    val forged = new UserAuthorization(Set(PrincipalId.NobodyMarker))
    hits(forged, vault) shouldBe empty
    index().collections.findAccessible(forged, CollectionPattern.Exact(vault)) shouldBe Right(Seq.empty)
    index().collections.canQuery(vault, member) shouldBe Right(false)
    index().collections.effectiveAccess(vault) shouldBe Right(EffectiveAccess.Nobody)
    index().collections.get(vault).map(_.map(_.visibility)) shouldBe Right(Some(Visibility.Nobody))
    // a public child of a closed collection is refused, as under any restricted one
    index().collections.create(CollectionConfig.parent(under("closed"), Visibility.Nobody)).isRight shouldBe true
    index().collections
      .create(CollectionConfig.leaf(under("closed/open"), Visibility.Public))
      .left
      .map(_.getClass) shouldBe
      Left(classOf[ValidationError])
  }

  it should "hide a document from every non-admin in a collection they may query" in {
    val docs = under("docs")
    index().collections.create(CollectionConfig.leaf(docs, Visibility.Public)).isRight shouldBe true
    ingest(docs, "open", Visibility.Public)
    ingest(docs, "closed", Visibility.Nobody)
    hits(UserAuthorization.Anonymous, docs) shouldBe Seq("open")
    hits(UserAuthorization.Admin, docs).toSet shouldBe Set("open", "closed")
  }

  "updateVisibility" should "close and reopen a collection" in {
    val hr   = group("hr2")
    val path = under("toggled")
    index().collections.create(CollectionConfig.leaf(path, Visibility.restrictedTo(hr))).isRight shouldBe true
    index().collections.updateVisibility(path, Visibility.Nobody).map(_.visibility) shouldBe Right(Visibility.Nobody)
    index().collections.canQuery(path, UserAuthorization(Set(hr))) shouldBe Right(false)
    index().collections.updateVisibility(path, Visibility.restrictedTo(hr)).isRight shouldBe true
    index().collections.canQuery(path, UserAuthorization(Set(hr))) shouldBe Right(true)
  }

  "The reads for one user" should "count only what it may read, and answer a hidden collection as a missing one" in {
    val hr      = group("hr3")
    val finance = group("finance3")
    val path    = under("counted")
    index().collections.create(CollectionConfig.leaf(path, Visibility.restrictedTo(hr, finance))).isRight shouldBe true
    ingest(path, "all", Visibility.Public)
    ingest(path, "hr-only", Visibility.restrictedTo(hr))
    ingest(path, "finance-only", Visibility.restrictedTo(finance))

    val hrUser = UserAuthorization(Set(hr))
    index().collections.countDocuments(path, hrUser) shouldBe Right(2L)
    index().collections.countChunks(path, hrUser) shouldBe Right(2L)
    index().collections.countDocuments(path, UserAuthorization.Admin) shouldBe Right(3L)
    index().stats(path, hrUser).map(_.documentCount) shouldBe Right(2L)

    val outsider = UserAuthorization(Set(group("other3")))
    index().collections.countDocuments(path, outsider).left.map(_.message.replace("counted", "no-such")) shouldBe
      index().collections.countDocuments(under("no-such"), outsider).left.map(_.message)
    index().collections.get(path, outsider) shouldBe Right(None)

    // a non-admin sees only its own principals; an admin the collection's full set
    index().collections.get(path, hrUser).map(_.map(_.queryableBy)) shouldBe Right(Some(Set(hr)))
    index().collections.findAccessible(hrUser, CollectionPattern.Exact(path)).map(_.map(_.queryableBy)) shouldBe
      Right(Seq(Set(hr)))
    index().collections.list(CollectionPattern.Exact(path), UserAuthorization.Admin).map(_.map(_.queryableBy)) shouldBe
      Right(Seq(Set(hr, finance)))
  }
}
