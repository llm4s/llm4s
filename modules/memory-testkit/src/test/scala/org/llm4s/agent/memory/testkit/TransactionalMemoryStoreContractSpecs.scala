package org.llm4s.agent.memory.testkit

import org.llm4s.agent.memory._

// `TransactionalMemoryStoreContract` over `llm4s-memory`'s stores; `PostgresMemoryStore` passes it in `modules/it`.

/** What the stores fail today (#3328). */
private[testkit] object KnownEvictionFailures {
  val tieOrder: Map[String, String] = Map(
    "evict memories of one importance and time by id, smallest UTF-8 bytes first" ->
      "#3328: MemoryBounds.overflow breaks ties by UTF-16 code units, not by recall's UTF-8 byte order"
  )
  val race: Map[String, String] = tieOrder ++ Map(
    "never evict a memory that a concurrent update made important" ->
      "#3328: update reads, then writes back, outside the transaction, so it re-inserts a memory evicted meanwhile"
  )
}

/** The contract over [[InMemoryStore]]: a value, so the concurrency cases, which need a second handle, are cancelled. */
class InMemoryTransactionalMemoryStoreSpec extends TransactionalMemoryStoreContract {
  override protected def knownFailures: Map[String, String] = KnownEvictionFailures.tieOrder
  protected def storeName: String                           = "InMemoryStore"
  protected def newStore(): TransactionalMemoryStore        = InMemoryStore.empty
}

/** The contract over [[SQLiteMemoryStore]], one in-memory database per case: one connection, so no second handle. */
class SqliteTransactionalMemoryStoreSpec extends TransactionalMemoryStoreContract {
  override protected def knownFailures: Map[String, String] = KnownEvictionFailures.tieOrder
  protected def storeName: String                           = "SQLiteMemoryStore"
  protected def newStore(): TransactionalMemoryStore =
    SQLiteMemoryStore.inMemory().fold(e => fail(e.message), identity)

  override protected def withStore[A](body: TransactionalMemoryStore => A): A = {
    val store = SQLiteMemoryStore.inMemory().fold(e => fail(e.message), identity)
    MemoryContractCases.after(store.close())(body(store))
  }
}

/** The contract over [[SQLiteMemoryStore]] on a file, the second handle another store on the same file. */
class SqliteFileTransactionalMemoryStoreSpec extends TransactionalMemoryStoreContract {
  override protected def knownFailures: Map[String, String] = KnownEvictionFailures.race
  protected def storeName: String                           = "SQLiteMemoryStore (file)"
  protected def newStore(): TransactionalMemoryStore        = fail("withStore is overridden")

  override protected def withStore[A](body: TransactionalMemoryStore => A): A =
    TempDirs.withDir("llm4s-contract-sqlite-tx") { dir =>
      val store = SQLiteMemoryStore(dir.resolve("memories.db").toString).fold(e => fail(e.message), identity)
      MemoryContractCases.after(store.close())(body(store))
    }

  override protected def withSecondHandle[A](store: TransactionalMemoryStore)(
    body: TransactionalMemoryStore => A
  ): A = {
    val path   = store.asInstanceOf[SQLiteMemoryStore].dbPath
    val second = SQLiteMemoryStore(path).fold(e => fail(e.message), identity)
    MemoryContractCases.after(second.close())(body(second))
  }
}

/** The contract over [[VectorMemoryStore]], transactional since it is a `SQLiteMemoryStore` (#3039). */
class VectorTransactionalMemoryStoreSpec extends TransactionalMemoryStoreContract {
  override protected def knownFailures: Map[String, String] = KnownEvictionFailures.tieOrder
  protected def storeName: String                           = "VectorMemoryStore"
  protected def newStore(): TransactionalMemoryStore =
    VectorMemoryStore.inMemory(MockEmbeddingService(8)).fold(e => fail(e.message), identity)

  override protected def withStore[A](body: TransactionalMemoryStore => A): A = {
    val store = VectorMemoryStore.inMemory(MockEmbeddingService(8)).fold(e => fail(e.message), identity)
    MemoryContractCases.after(store.close())(body(store))
  }
}

/** The contract over [[VectorMemoryStore]] on a file, the second handle another store on the same file. */
class VectorFileTransactionalMemoryStoreSpec extends TransactionalMemoryStoreContract {
  override protected def knownFailures: Map[String, String] = KnownEvictionFailures.race
  private def service: EmbeddingService                     = MockEmbeddingService(8)
  protected def storeName: String                           = "VectorMemoryStore (file)"
  protected def newStore(): TransactionalMemoryStore        = fail("withStore is overridden")

  override protected def withStore[A](body: TransactionalMemoryStore => A): A =
    TempDirs.withDir("llm4s-contract-vector-tx") { dir =>
      val store = VectorMemoryStore(dir.resolve("memories.db").toString, service).fold(e => fail(e.message), identity)
      MemoryContractCases.after(store.close())(body(store))
    }

  override protected def withSecondHandle[A](store: TransactionalMemoryStore)(
    body: TransactionalMemoryStore => A
  ): A = {
    val path   = store.asInstanceOf[VectorMemoryStore].underlying.dbPath
    val second = VectorMemoryStore(path, service).fold(e => fail(e.message), identity)
    MemoryContractCases.after(second.close())(body(second))
  }
}
