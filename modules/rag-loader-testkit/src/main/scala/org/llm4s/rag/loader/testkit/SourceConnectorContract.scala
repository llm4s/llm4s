package org.llm4s.rag.loader.testkit

import org.llm4s.annotation.Experimental
import org.llm4s.rag.loader.*
import org.llm4s.types.Result
import org.scalatest.Assertion
import org.scalatest.funsuite.AnyFunSuiteLike
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets.UTF_8

/**
 * A source a [[SourceConnectorContract]] can change, and the connectors over it. Documents are named by the test; the
 * connector gives them ids of its own.
 */
@Experimental
trait ConnectorFixture extends AutoCloseable {

  /**
   * A new connector over the same source, as after a restart. It must page: at most three documents to a page, or the
   * cases that stop between pages test nothing, and fail.
   */
  def connect(): SourceConnector

  /** Creates or replaces the document `name`, and returns its id. */
  def put(name: String, content: String): String

  /** Deletes the document `name`. */
  def delete(name: String): Unit

  /** Changes only the readers of `name`; false when this source has no readers of its own, which skips that case. */
  def setReaders(name: String, readers: Readers): Boolean = false

  /**
   * Whether an incremental round reports deletions. When false, deletions are looked for only after a full round; a
   * connector whose rounds are all full leaves it true, as every round shows them.
   */
  def reportsDeletions: Boolean = true

  override def close(): Unit = ()
}

/**
 * The contract every [[org.llm4s.rag.loader.SourceConnector]] must meet (#4290), as a ScalaTest suite: mix it into a
 * spec and implement [[newFixture]]:
 *
 * {{{
 * class GitConnectorContractSpec extends AnyFunSuite with SourceConnectorContract {
 *   protected def newFixture(): ConnectorFixture = new GitFixture()
 * }
 * }}}
 *
 * Each case syncs the source as an application would - store a page, then save its cursor; remove unlisted documents
 * after a full round - and compares what it then holds with the source. The cases stop the application after every page,
 * before and after it saved the cursor, and continue from the last saved one with a new connector.
 */
@Experimental
trait SourceConnectorContract extends AnyFunSuiteLike with Matchers {

  /** A new, empty source. The suite closes it. */
  protected def newFixture(): ConnectorFixture

  private val MaxPages = 1000

  private def ok[A](result: Result[A]): A = result.fold(e => fail(e.formatted), identity)

  /** What an application holds: each document's entry, those the current round listed, and the cursor. */
  final private class Application {
    var held: Map[String, DocumentChange.Present] = Map.empty
    var listed: Set[String]                       = Set.empty
    var roundOpen: Boolean                        = false
    var cursor: Option[SyncCursor]                = None

    /** Stores one page and, unless `crash`, saves its cursor. Returns the page. */
    def step(connector: SourceConnector, crash: Boolean = false): ChangePage =
      ok(connector.changes(cursor)) match {
        case ChangesResult.CursorExpired => fail(s"${connector.description} expired a cursor it had just given")
        case ChangesResult.Page(page) =>
          if (!roundOpen) listed = Set.empty
          roundOpen = true
          page.changes.foreach {
            case present: DocumentChange.Present =>
              held += present.id -> present
              listed += present.id
            case DocumentChange.Deleted(id) =>
              held -= id
              listed -= id
          }
          if (!crash) {
            if (page.completesFullListing) held = held.view.filterKeys(listed).toMap
            cursor = Some(page.cursor)
            roundOpen = page.hasMore
          }
          page
      }

    /** Syncs until a round ends; returns the pages it took. */
    def finishRound(connector: SourceConnector): Seq[ChangePage] = {
      @scala.annotation.tailrec
      def go(seen: Vector[ChangePage]): Vector[ChangePage] = {
        if (seen.size >= MaxPages) fail(s"the round had not ended after $MaxPages pages")
        val page = step(connector)
        if (page.hasMore) go(seen :+ page) else seen :+ page
      }
      go(Vector.empty)
    }

    /** Asks for a full round, as an application does now and then to find deletions the source did not report. */
    def startAgain(): Unit = {
      cursor = None
      roundOpen = false
    }
  }

  private val names = (1 to 7).map(i => s"doc-$i.txt")

  /** A source of seven documents, and the ids they have. */
  private def withSource(test: (ConnectorFixture, Map[String, String]) => Assertion): Assertion = {
    val fixture = newFixture()
    scala.util.Using.resource(fixture) { source =>
      test(source, names.map(name => name -> source.put(name, s"$name, first version")).toMap)
    }
  }

  private def using[A](fixture: ConnectorFixture)(f: SourceConnector => A): A =
    scala.util.Using.resource(fixture.connect())(f)

  private def version(change: DocumentChange.Present): Option[String] = change.ref.toVersion.map(_.contentHash)

  private def entries(app: Application): Map[String, (Option[String], Readers)] =
    app.held.view.mapValues(change => (version(change), change.readers)).toMap

  /** What `app` holds is what the source holds: `ids`, at the versions and readers a new full listing gives. */
  private def inStep(app: Application, fixture: ConnectorFixture, ids: Iterable[String]): Assertion = {
    val fresh = new Application
    using(fixture)(fresh.finishRound)
    fresh.held.keySet shouldBe ids.toSet
    entries(app) shouldBe entries(fresh)
  }

  /** Changes, adds and deletes documents, on the first pages and the last; returns the ids the source then holds. */
  private def edit(fixture: ConnectorFixture, ids: Map[String, String]): Set[String] = {
    fixture.put("doc-1.txt", "doc-1, second version")
    fixture.put("doc-6.txt", "doc-6, second version")
    fixture.delete("doc-2.txt")
    fixture.delete("doc-7.txt")
    val added = Seq(fixture.put("doc-0.txt", "new, listed first"), fixture.put("doc-8.txt", "new, listed last"))
    (ids - "doc-2.txt" - "doc-7.txt").values.toSet ++ added
  }

  /**
   * Finishes the round `app` was in and runs one more, after which every change must be known. A source that does not
   * report deletions is then asked for a full round, but only once its changes were checked without one.
   */
  private def catchUp(app: Application, fixture: ConnectorFixture, ids: Set[String]): Assertion = {
    if (app.roundOpen) using(fixture)(app.finishRound)
    using(fixture)(app.finishRound)
    if (!fixture.reportsDeletions) {
      val fresh = new Application
      using(fixture)(fresh.finishRound)
      entries(app).view.filterKeys(ids).toMap shouldBe entries(fresh)
      app.startAgain()
      using(fixture)(app.finishRound)
    }
    inStep(app, fixture, ids)
  }

  test("SourceConnectorContract: a sync with no cursor is a full listing of every document, with its version") {
    withSource { (fixture, ids) =>
      val app   = new Application
      val pages = using(fixture)(app.finishRound)
      pages.map(_.listing).distinct shouldBe Seq(Listing.Full)
      withClue("the fixture must page, or no case can stop between pages: ")(pages.size should be > 1)
      app.held.keySet shouldBe ids.values.toSet
      app.held.values.foreach(change => withClue(s"${change.id}: ")(version(change) should not be empty))
      succeed
    }
  }

  test("SourceConnectorContract: stopping after any page, saved or not, misses nothing of the first round") {
    withSource { (fixture, ids) =>
      val pages = using(fixture)((new Application).finishRound).size
      for {
        stopAt <- 0 until pages
        saved  <- Seq(true, false)
      } withClue(s"stopped after page ${stopAt + 1}, cursor saved: $saved: ") {
        val app = new Application
        using(fixture) { connector =>
          (0 until stopAt).foreach(_ => app.step(connector))
          app.step(connector, crash = !saved)
        }
        if (app.roundOpen) using(fixture)(app.finishRound)
        inStep(app, fixture, ids.values)
      }
      succeed
    }
  }

  test("SourceConnectorContract: stopping after any page misses no change and no deletion of a later round") {
    // One source for each place to stop, edited once: pages are counted on the first.
    val pages = withPages { (fixture, ids, app) =>
      edit(fixture, ids)
      using(fixture)(app.finishRound).size
    }
    for {
      stopAt <- 0 until pages
      saved  <- Seq(true, false)
    } withClue(s"stopped after page ${stopAt + 1}, cursor saved: $saved: ") {
      withPages { (fixture, ids, app) =>
        val now = edit(fixture, ids)
        using(fixture) { connector =>
          (0 until stopAt).foreach(_ => app.step(connector))
          app.step(connector, crash = !saved)
        }
        catchUp(app, fixture, now)
      }
    }
    succeed
  }

  test("SourceConnectorContract: a change made while a round runs is reported by that round or the next") {
    val pages = withPages { (fixture, _, app) =>
      app.startAgain(); using(fixture)(app.finishRound).size
    }
    (0 until pages).foreach { editAfter =>
      withClue(s"edited after page $editAfter: ") {
        withSource { (fixture, ids) =>
          val app = new Application
          using(fixture)(connector => (0 until editAfter).foreach(_ => app.step(connector)))
          val now = edit(fixture, ids)
          catchUp(app, fixture, now)
        }
      }
    }
    succeed
  }

  test("SourceConnectorContract: every page of a round has the same listing") {
    withPages { (fixture, ids, app) =>
      edit(fixture, ids)
      using(fixture)(app.finishRound).map(_.listing).distinct should have size 1
    }
    succeed
  }

  test("SourceConnectorContract: a cursor the connector never gave is expired, not an empty page") {
    withSource { (fixture, _) =>
      using(fixture)(_.changes(Some(SyncCursor("not a cursor of this source")))) shouldBe
        Right(ChangesResult.CursorExpired)
    }
  }

  test("SourceConnectorContract: read answers a listed document by id, and Gone once it is deleted") {
    withSource { (fixture, ids) =>
      using(fixture) { connector =>
        val id = ids("doc-3.txt")
        ok(connector.read(id)) match {
          case ReadResult.Found(document) =>
            document.ref.id shouldBe id
            new String(document.content, UTF_8) should include("doc-3.txt, first version")
            val app = new Application
            app.finishRound(connector)
            document.ref.toVersion.map(_.contentHash) shouldBe version(app.held(id))
          case other => fail(s"read($id) answered $other")
        }
        fixture.delete("doc-3.txt")
        ok(connector.read(id)) shouldBe ReadResult.Gone
      }
    }
  }

  test("SourceConnectorContract: a change to the readers alone is reported") {
    withPages { (fixture, ids, app) =>
      val readers = Readers.restricted(Set("ann"), Set("staff"))
      assume(fixture.setReaders("doc-4.txt", readers), "this source has no readers of its own")
      using(fixture)(app.finishRound)
      app.held(ids("doc-4.txt")).readers shouldBe readers
      inStep(app, fixture, ids.values)
    }
    succeed
  }

  /** [[withSource]], after a first complete round. */
  private def withPages[A](test: (ConnectorFixture, Map[String, String], Application) => A): A =
    scala.util.Using.resource(newFixture()) { fixture =>
      val ids = names.map(name => name -> fixture.put(name, s"$name, first version")).toMap
      val app = new Application
      using(fixture)(app.finishRound)
      test(fixture, ids, app)
    }
}
