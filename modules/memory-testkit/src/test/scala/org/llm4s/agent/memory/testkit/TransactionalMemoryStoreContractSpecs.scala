package org.llm4s.agent.memory.testkit

import org.llm4s.agent.memory._

// `TransactionalMemoryStoreContract` over `llm4s-memory`'s stores; `PostgresMemoryStore` passes it in `modules/it`.

/** The contract over [[InMemoryStore]]: a value, so the concurrency cases, which need a second handle, are cancelled. */
class InMemoryTransactionalMemoryStoreSpec extends TransactionalMemoryStoreContract {
  protected def storeName: String                    = "InMemoryStore"
  protected def newStore(): TransactionalMemoryStore = InMemoryStore.empty
}

/** The contract over [[SQLiteMemoryStore]], one in-memory database per case: one connection, so no second handle. */
class SqliteTransactionalMemoryStoreSpec extends TransactionalMemoryStoreContract {
  protected def storeName: String = "SQLiteMemoryStore"
  protected def newStore(): TransactionalMemoryStore =
    SQLiteMemoryStore.inMemory().fold(e => fail(e.message), identity)

  override protected def withStore[A](body: TransactionalMemoryStore => A): A = {
    val store = SQLiteMemoryStore.inMemory().fold(e => fail(e.message), identity)
    MemoryContractCases.after(store.close())(body(store))
  }
}

/** The contract over [[SQLiteMemoryStore]] on a file, the second handle another store on the same file. */
class SqliteFileTransactionalMemoryStoreSpec extends TransactionalMemoryStoreContract {
  protected def storeName: String                    = "SQLiteMemoryStore (file)"
  protected def newStore(): TransactionalMemoryStore = fail("withStore is overridden")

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
  protected def storeName: String = "VectorMemoryStore"
  protected def newStore(): TransactionalMemoryStore =
    VectorMemoryStore.inMemory(MockEmbeddingService(8)).fold(e => fail(e.message), identity)

  override protected def withStore[A](body: TransactionalMemoryStore => A): A = {
    val store = VectorMemoryStore.inMemory(MockEmbeddingService(8)).fold(e => fail(e.message), identity)
    MemoryContractCases.after(store.close())(body(store))
  }
}

/** The contract over [[VectorMemoryStore]] on a file, the second handle another store on the same file. */
class VectorFileTransactionalMemoryStoreSpec extends TransactionalMemoryStoreContract {
  private def service: EmbeddingService              = MockEmbeddingService(8)
  protected def storeName: String                    = "VectorMemoryStore (file)"
  protected def newStore(): TransactionalMemoryStore = fail("withStore is overridden")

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
