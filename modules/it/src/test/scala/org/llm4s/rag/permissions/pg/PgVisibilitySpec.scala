package org.llm4s.rag.permissions.pg

import org.llm4s.error.ValidationError
import org.llm4s.it.Tier
import org.llm4s.it.tags.Docker
import org.llm4s.rag.permissions._
import org.llm4s.security.Secret
import org.llm4s.types.Result
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.sql.{ Connection, DriverManager }
import scala.concurrent.{ Await, Future }
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.duration.*
import scala.util.Using

/**
 * [[Visibility]] and the per-user reads against Postgres (#3350): a collection or document no one may read is hidden
 * from every non-admin and stored without a schema change; counts and listings for a user count only what it may
 * read; `findAccessible` hands a non-admin only its own principals. A visibility is updated only if it is still the one
 * the caller read, whatever another connection does meanwhile (#4254).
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

  "updateVisibility with an expected set" should "write when the collection still has it" in {
    val (hr, finance) = (group("cas-hr"), group("cas-finance"))
    val path          = leaf("cas-match", Visibility.restrictedTo(hr))
    collections.updateVisibility(path, Visibility.restrictedTo(finance), Set(hr)).map(_.queryableBy) shouldBe
      Right(Set(finance))
    collections.get(path).map(_.map(_.queryableBy)) shouldBe Right(Some(Set(finance)))
  }

  it should "change nothing and answer VisibilityConflict when the collection has another" in {
    val (hr, finance) = (group("cas-hr"), group("cas-finance"))
    val path          = leaf("cas-mismatch", Visibility.restrictedTo(hr, finance))
    val before        = rowVersion(path)
    Seq(Set(hr), Set.empty[PrincipalId], Set(hr, finance, group("cas-other"))).foreach { stale =>
      collections.updateVisibility(path, Visibility.Public, stale) shouldBe Left(VisibilityConflict(path))
    }
    rowVersion(path) shouldBe before
  }

  it should "compare as sets: the stored order and duplicates do not matter" in {
    val (hr, finance) = (group("cas-hr"), group("cas-finance"))
    val path          = leaf("cas-order", Visibility.restrictedTo(hr))
    Using.resource(connect()) { conn =>
      execute(
        conn,
        s"UPDATE llm4s_collections SET queryable_by = '{${finance.value},${hr.value},${finance.value}}' " +
          s"WHERE path = '${path.value}'"
      )
    }
    collections.updateVisibility(path, Visibility.restrictedTo(hr), Set(hr, finance)).map(_.queryableBy) shouldBe
      Right(Set(hr))
  }

  it should "take an empty set for a public collection, and round-trip Nobody" in {
    val path   = leaf("cas-public", Visibility.Public)
    val closed = collections.updateVisibility(path, Visibility.Nobody, Set.empty)
    closed.map(_.visibility) shouldBe Right(Visibility.Nobody)
    collections.updateVisibility(path, Visibility.Public, Set.empty) shouldBe Left(VisibilityConflict(path))
    closed
      .flatMap(read => collections.updateVisibility(path, Visibility.Public, read.queryableBy))
      .map(_.visibility) shouldBe Right(Visibility.Public)
  }

  it should "answer a missing collection as the unconditional update does" in {
    Seq(under("cas-missing"), under("cas-missing/child")).foreach { path =>
      val conditional = collections.updateVisibility(path, Visibility.Nobody, Set.empty)
      conditional.fold(_.message, _ => "updated") should include(s"Collection not found: ${path.value}")
      conditional shouldBe collections.updateVisibility(path, Visibility.Nobody)
    }
  }

  it should "refuse a public collection under a restricted parent, as the unconditional update does" in {
    val hr = group("cas-hr")
    collections.create(CollectionConfig.parent(under("cas-closed"), Visibility.restrictedTo(hr))).isRight shouldBe true
    val path    = leaf("cas-closed/child", Visibility.restrictedTo(hr))
    val refused = collections.updateVisibility(path, Visibility.Public, Set(hr))
    refused.left.map(_.getClass) shouldBe Left(classOf[ValidationError])
    refused shouldBe collections.updateVisibility(path, Visibility.Public)
    collections.get(path).map(_.map(_.queryableBy)) shouldBe Right(Some(Set(hr)))
  }

  it should "let exactly one of two concurrent updates with the same expected set win" in {
    val (hr, finance, legal) = (group("cas-hr"), group("cas-finance"), group("cas-legal"))
    val path                 = leaf("cas-race", Visibility.restrictedTo(hr))
    val results = whileHolding(s"SELECT 1 FROM llm4s_collections WHERE path = '${path.value}' FOR UPDATE")(
      Seq(finance, legal).map(p => () => collections.updateVisibility(path, Visibility.restrictedTo(p), Set(hr)))
    )
    results.collect { case Left(e) => e } shouldBe Seq(VisibilityConflict(path))
    val winner = results.collect { case Right(updated) => updated.queryableBy }
    winner should have size 1
    collections.get(path).map(_.map(_.queryableBy)) shouldBe Right(winner.headOption)
  }

  Seq[(String, (CollectionPath, PrincipalId) => Result[Collection])](
    "conditional"   -> ((path, hr) => collections.updateVisibility(path, Visibility.Public, Set(hr))),
    "unconditional" -> ((path, _) => collections.updateVisibility(path, Visibility.Public))
  ).foreach { case (name, update) =>
    s"The $name updateVisibility" should "not make a child public under a parent that is being restricted" in {
      val hr     = group("cas-hr")
      val parent = under(s"cas-parent-$name")
      collections.create(CollectionConfig.parent(parent, Visibility.Public)).isRight shouldBe true
      val child = leaf(s"cas-parent-$name/child", Visibility.restrictedTo(hr))
      val results = whileHolding(
        s"UPDATE llm4s_collections SET queryable_by = '{${hr.value}}' WHERE path = '${parent.value}'"
      )(Seq(() => update(child, hr)))
      results.map(_.left.map(_.getClass)) shouldBe Seq(Left(classOf[ValidationError]))
      collections.get(child).map(_.map(_.queryableBy)) shouldBe Right(Some(Set(hr)))
    }
  }

  private def collections: CollectionStore = index().collections

  private def leaf(name: String, visibility: Visibility): CollectionPath = {
    val path = under(name)
    collections.create(CollectionConfig.leaf(path, visibility)).map(_.path) shouldBe Right(path)
    path
  }

  private def connect(): Connection = DriverManager.getConnection(pgUrl.get, pgUser, pgPassword.reveal)

  private def execute(conn: Connection, sql: String): Unit = {
    Using.resource(conn.createStatement())(_.execute(sql))
    ()
  }

  /** The row's `xmin` and `updated_at`, which any write to it changes, and its principals. */
  private def rowVersion(path: CollectionPath): String =
    Using.resource(connect()) { conn =>
      Using.resource(
        conn.prepareStatement(
          "SELECT concat_ws(' ', xmin, updated_at, queryable_by) FROM llm4s_collections WHERE path = ?"
        )
      ) { stmt =>
        stmt.setString(1, path.value)
        Using.resource(stmt.executeQuery()) { rs =>
          rs.next()
          rs.getString(1)
        }
      }
    }

  /**
   * Runs `updates` at once while another transaction holds the locks `sql` takes, and commits it only when every update
   * waits for it, directly or behind another update. An update that takes no lock finishes instead, and its result
   * shows it.
   */
  private def whileHolding(sql: String)(updates: Seq[() => Result[Collection]]): Seq[Result[Collection]] =
    Using.resource(connect()) { holder =>
      holder.setAutoCommit(false)
      execute(holder, sql)
      val running  = updates.map(update => Future(update()))
      val deadline = 60.seconds.fromNow
      def settled  = waitingFor(holder) + running.count(_.isCompleted) == updates.size
      while (!settled && deadline.hasTimeLeft()) Thread.sleep(20)
      withClue("the updates never waited for the held lock: ")(settled shouldBe true)
      holder.commit()
      Await.result(Future.sequence(running), 60.seconds)
    }

  /** How many backends running a statement on `llm4s_collections` wait for a lock `holder` has, or behind one that does. */
  private def waitingFor(holder: Connection): Int =
    Using.resource(holder.createStatement()) { stmt =>
      // within a transaction pg_stat_activity is otherwise read once and cached
      stmt.execute("SELECT pg_stat_clear_snapshot()")
      Using.resource(stmt.executeQuery("""
        WITH RECURSIVE waiting(pid) AS (
          SELECT pg_backend_pid()
          UNION
          SELECT a.pid FROM pg_stat_activity a JOIN waiting w ON w.pid = ANY(pg_blocking_pids(a.pid))
          WHERE a.wait_event_type = 'Lock' AND a.query LIKE '%llm4s_collections%'
        )
        SELECT count(*) - 1 FROM waiting
      """)) { rs =>
        rs.next()
        rs.getInt(1)
      }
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
