package org.llm4s.agent.memory.testkit

import org.llm4s.agent.memory._

import java.nio.file.{ Files, Path }
import java.util.Comparator
import scala.util.Using

// `MemoryStoreContract` over `llm4s-memory`'s stores. They pass it here, in the testkit's own tests, because
// `llm4s-memory`'s tests cannot depend on the testkit (a project cycle); `PostgresMemoryStore` passes it in `modules/it`.
// `memoryTestkit` is a whole module of `project/PlatformTests.scala`, so the file-backed specs run on Windows.

/** A temporary directory per store, deleted with everything in it once the store is released. */
private[testkit] object TempDirs {

  def withDir[A](prefix: String)(body: Path => A): A = {
    val dir = Files.createTempDirectory(prefix)
    MemoryContractCases.after(delete(dir))(body(dir))
  }

  private def delete(dir: Path): Unit =
    Using.resource(Files.walk(dir))(paths =>
      paths.sorted(Comparator.reverseOrder[Path]()).forEach(p => Files.deleteIfExists(p): Unit)
    )
}

/** The contract over [[InMemoryStore]], a keyword store. */
class InMemoryStoreContractSpec extends MemoryStoreContract {
  protected def storeName: String                                                     = "InMemoryStore"
  protected def semantic: Boolean                                                     = false
  protected def withStore[A](embeddings: EmbeddingService)(body: MemoryStore => A): A = body(InMemoryStore.empty)
}

/** The contract over [[EmbeddingMemoryStore]], an `InMemoryStore` searched by embedding. */
class EmbeddingMemoryStoreContractSpec extends MemoryStoreContract {
  protected def storeName: String = "EmbeddingMemoryStore"
  protected def semantic: Boolean = true
  protected def withStore[A](embeddings: EmbeddingService)(body: MemoryStore => A): A =
    body(EmbeddingMemoryStore.empty(embeddings))
}

/** The contract over [[SQLiteMemoryStore]], in memory. */
class SqliteMemoryStoreContractSpec extends MemoryStoreContract {
  protected def storeName: String = "SQLiteMemoryStore"
  protected def semantic: Boolean = false
  protected def withStore[A](embeddings: EmbeddingService)(body: MemoryStore => A): A = {
    val store = SQLiteMemoryStore.inMemory().fold(e => fail(e.message), identity)
    MemoryContractCases.after(store.close())(body(store))
  }
}

/** The contract over [[SQLiteMemoryStore]] with an embedding service: semantic and transactional (#3039). */
class SqliteSemanticMemoryStoreContractSpec extends MemoryStoreContract {
  protected def storeName: String = "SQLiteMemoryStore (semantic)"
  protected def semantic: Boolean = true
  protected def withStore[A](embeddings: EmbeddingService)(body: MemoryStore => A): A = {
    val store = SQLiteMemoryStore.withEmbeddingService(":memory:", embeddings).fold(e => fail(e.message), identity)
    MemoryContractCases.after(store.close())(body(store))
  }
}

/** The contract over [[SQLiteMemoryStore]] on a file: a store that writes in place, and outlives its close. */
class SqliteFileMemoryStoreContractSpec extends MemoryStoreContract {
  override protected def expectDurable: Boolean = true
  protected def storeName: String               = "SQLiteMemoryStore (file)"
  protected def semantic: Boolean               = false

  protected def withStore[A](embeddings: EmbeddingService)(body: MemoryStore => A): A =
    TempDirs.withDir("llm4s-contract-sqlite") { dir =>
      val store = SQLiteMemoryStore(dir.resolve("memories.db").toString).fold(e => fail(e.message), identity)
      MemoryContractCases.after(store.close())(body(store))
    }

  override protected def withReopened[A](store: MemoryStore, embeddings: EmbeddingService)(body: MemoryStore => A): A =
    store match {
      case s: SQLiteMemoryStore =>
        s.close()
        val again = SQLiteMemoryStore(s.dbPath).fold(e => fail(e.message), identity)
        MemoryContractCases.after(again.close())(body(again))
      case other => fail(s"not a SQLiteMemoryStore: $other")
    }
}

/** The contract over [[VectorMemoryStore]], in memory. */
class VectorMemoryStoreContractSpec extends MemoryStoreContract {
  protected def storeName: String = "VectorMemoryStore"
  protected def semantic: Boolean = true
  protected def withStore[A](embeddings: EmbeddingService)(body: MemoryStore => A): A = {
    val store = VectorMemoryStore.inMemory(embeddings).fold(e => fail(e.message), identity)
    MemoryContractCases.after(store.close())(body(store))
  }
}

/** The contract over [[VectorMemoryStore]] on a file. */
class VectorFileMemoryStoreContractSpec extends MemoryStoreContract {
  override protected def expectDurable: Boolean = true
  protected def storeName: String               = "VectorMemoryStore (file)"
  protected def semantic: Boolean               = true

  protected def withStore[A](embeddings: EmbeddingService)(body: MemoryStore => A): A =
    TempDirs.withDir("llm4s-contract-vector") { dir =>
      val store =
        VectorMemoryStore(dir.resolve("memories.db").toString, embeddings).fold(e => fail(e.message), identity)
      MemoryContractCases.after(store.close())(body(store))
    }

  override protected def withReopened[A](store: MemoryStore, embeddings: EmbeddingService)(body: MemoryStore => A): A =
    store match {
      case s: VectorMemoryStore =>
        s.close()
        val again = VectorMemoryStore(s.underlying.dbPath, embeddings).fold(e => fail(e.message), identity)
        MemoryContractCases.after(again.close())(body(again))
      case other => fail(s"not a VectorMemoryStore: $other")
    }
}
