package org.llm4s.vectorstore

import cats.effect.{ IO, Resource }
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import org.llm4s.it.tags.Docker
import org.llm4s.vectorstore.skunk.SkunkVectorStore
import org.llm4s.vectorstore.testkit.VectorStoreContract
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import org.typelevel.otel4s.metrics.Meter
import org.typelevel.otel4s.trace.Tracer
import _root_.skunk.Session

import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import scala.concurrent.duration.*

private object SkunkPools {
  val closers = new ConcurrentHashMap[VectorStore, IO[Unit]]()
  def open(url: String, max: Int): Resource[IO, Resource[IO, Session[IO]]] = {
    given Meter[IO]  = Meter.noop[IO]
    given Tracer[IO] = Tracer.noop[IO]
    val uri          = URI.create(url.stripPrefix("jdbc:"))
    Session
      .Builder[IO]
      .withHost(uri.getHost)
      .withPort(if (uri.getPort < 0) 5432 else uri.getPort)
      .withUserAndPassword(PgContractTables.user, PgContractTables.password.reveal)
      .withDatabase(uri.getPath.stripPrefix("/"))
      .pooled(max)
  }
}

/** `SkunkVectorStore` against pgvector passes [[VectorStoreContract]] (#4520). */
@Docker
class SkunkVectorStoreContractSpec extends AnyFunSuite with VectorStoreContract {
  override protected def supportsRanges: Boolean   = true
  override protected def supportsTimes: Boolean    = true
  override protected def supportsIntegers: Boolean = true
  override protected def supportsLists: Boolean    = true

  protected def newStore(): VectorStore = {
    var closer: IO[Unit] = IO.unit
    val store = PgContractTables.open("skunk", base => Seq(base)) { (url, table) =>
      val (pool, close) = SkunkPools.open(url, 4).allocated.unsafeRunSync()
      closer = close
      SkunkVectorStore.create(pool, table).unsafeRunSync().fold(e => fail(e.message), _.blocking)
    }
    SkunkPools.closers.put(store, closer)
    store
  }

  override protected def releaseStore(store: VectorStore): Unit = {
    Option(SkunkPools.closers.remove(store)).foreach(_.unsafeRunSync())
    PgContractTables.drop(store)
  }
}

/** The JDBC and Skunk stores read each other's rows, and a cancelled or full pool recovers. */
@Docker
class SkunkPgCompatibilitySpec extends AnyFunSuite with Matchers {

  private val record = VectorRecord("a", Array(1f, 0f, 0f), Some("héllo '?' $1"), Map("k" -> "v ?"))

  private def withStores[A](max: Int)(test: (PgVectorStore, SkunkVectorStore) => IO[A]): A = {
    var jdbc: PgVectorStore = null
    val owned = PgContractTables.open("compat", base => Seq(base)) { (url, table) =>
      jdbc =
        PgVectorStore(url, PgContractTables.user, PgContractTables.password, table).fold(e => fail(e.message), identity)
      (url, table)
    }
    val (url, table) = owned
    try
      SkunkPools
        .open(url, max)
        .use(pool =>
          SkunkVectorStore.create(pool, table).flatMap(r => test(jdbc, r.fold(e => fail(e.message), identity)))
        )
        .timeout(1.minute)
        .unsafeRunSync()
    finally {
      jdbc.close()
      PgContractTables.drop(owned)
    }
  }

  test("data written by the JDBC store is read by the Skunk store") {
    withStores(2) { (jdbc, skunkStore) =>
      for {
        _     <- IO.blocking(jdbc.upsert(record) shouldBe Right(()))
        got   <- skunkStore.get("a")
        found <- skunkStore.search(Array(1f, 0f, 0f), 5, Some(MetadataFilter.Equals("k", "v ?")))
      } yield {
        got shouldBe Right(Some(record))
        found.map(_.map(_.record)) shouldBe Right(Seq(record))
      }
    }
  }

  test("data written by the Skunk store is read by the JDBC store") {
    withStores(2) { (jdbc, skunkStore) =>
      for {
        written <- skunkStore.upsert(record)
        got     <- IO.blocking(jdbc.get("a"))
      } yield {
        written shouldBe Right(())
        got shouldBe Right(Some(record))
      }
    }
  }

  test("a batch with a row the server refuses writes nothing") {
    withStores(1) { (_, store) =>
      val refused = record.copy(id = "b", content = Some("nul \u0000"))
      for {
        written <- store.upsertBatch(Seq(record, refused))
        count   <- store.count(None)
      } yield {
        written.isLeft shouldBe true
        count shouldBe Right(0L)
      }
    }
  }

  test("an over-limit filter returns a short error and the session stays usable") {
    withStores(1) { (_, store) =>
      val filter = MetadataFilter.In("k", (1 to Short.MaxValue.toInt).map(_.toString).toSet)
      for {
        result <- store.count(Some(filter))
        count  <- store.count(None)
      } yield {
        result.fold(_.message, _ => fail("Expected the parameter limit to fail")) shouldBe
          "Processing failed during skunk-vector-store: Failed to count: Statement has more than 32767 parameters."
        count shouldBe Right(0L)
      }
    }
  }

  test("a pool of one session serves concurrent and cancelled operations") {
    withStores(1) { (_, store) =>
      for {
        cancelled <- (1 to 20).toList.traverse(n => store.upsert(record.copy(id = s"c$n")).start)
        _         <- cancelled.traverse_(_.cancel)
        written   <- (1 to 20).toList.parTraverse(n => store.upsert(record.copy(id = s"d$n")))
        found     <- store.getBatch((1 to 20).map(n => s"d$n"))
      } yield {
        written.forall(_.isRight) shouldBe true
        found.map(_.size) shouldBe Right(20)
      }
    }
  }
}
