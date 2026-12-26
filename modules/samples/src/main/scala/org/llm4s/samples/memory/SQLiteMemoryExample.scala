package org.llm4s.samples.memory

import org.llm4s.agent.memory._
import org.llm4s.types.Result
import org.slf4j.LoggerFactory

import java.nio.file.{ Files, Path }

/**
 * Example demonstrating persistent memory storage with SQLite.
 *
 * This example shows how to:
 * - Create a file-based SQLite memory store
 * - Persist memories across sessions
 * - Use full-text search
 * - Handle database lifecycle
 *
 * Run with: sbt "samples/runMain org.llm4s.samples.memory.SQLiteMemoryExample"
 */
object SQLiteMemoryExample {
  private val logger = LoggerFactory.getLogger(getClass)

  /** What the example stored, found and recovered, so a test can check it without reading the log. */
  private[samples] final case class Summary(
    stored: Long,
    byType: Map[MemoryType, Long],
    functionalSearch: Seq[ScoredMemory],
    knowledge: Seq[String],
    scalaFacts: Seq[String],
    recovered: Long,
    jvmSearch: Seq[ScoredMemory],
    context: String
  )

  private[samples] val ScalaEntity = EntityId.fromName("Scala Language")

  /** Opens the database at `dbPath`, runs `use` on it and closes it again, whether `use` succeeds or fails. */
  private def withStore[A](dbPath: Path)(use: SQLiteMemoryStore => Result[A]): Result[A] =
    SQLiteMemoryStore(dbPath.toString).flatMap { store =>
      try use(store)
      finally store.close()
    }

  /** Parts 1 and 2: fill the store and query it. */
  private def populateAndQuery(
    store: SQLiteMemoryStore
  ): Result[(Long, Map[MemoryType, Long], Seq[ScoredMemory], Seq[String], Seq[String])] =
    for {
      _ <- store.store(
        Memory.fromKnowledge(
          "Scala is a multi-paradigm programming language ...",
          source = "scala-docs",
          chunkIndex = Some(1)
        )
      )
      _ <- store.store(
        Memory.fromKnowledge(
          "Scala runs on the Java Virtual Machine (JVM) and is fully interoperable with Java.",
          source = "scala-docs",
          chunkIndex = Some(2)
        )
      )
      _ <- store.store(
        Memory.fromKnowledge(
          "Functional programming emphasizes immutability and pure functions without side effects.",
          source = "fp-guide",
          chunkIndex = Some(1)
        )
      )
      _ <- store.store(
        Memory.forEntity(ScalaEntity, "Scala Language", "Created by Martin Odersky", "programming_language")
      )
      _ <- store.store(
        Memory.forEntity(ScalaEntity, "Scala Language", "First released in 2004", "programming_language")
      )
      _ <- store.store(Memory.fromConversation("What is Scala?", "user", Some("conv-1")))
      _ <- store.store(Memory.fromConversation("Scala is a programming language...", "assistant", Some("conv-1")))

      stats      <- store.stats
      functional <- store.search("functional programming", 3)
      knowledge  <- store.recall(MemoryFilter.ByType(MemoryType.Knowledge))
      scalaFacts <- store.recall(MemoryFilter.ByEntity(ScalaEntity))
    } yield (stats.totalMemories, stats.byType, functional, knowledge.map(_.content), scalaFacts.map(_.content))

  /** Part 3: what a reopened store holds. */
  private def recover(store: SQLiteMemoryStore): Result[(Long, Seq[ScoredMemory])] =
    for {
      count <- store.count()
      jvm   <- store.search("JVM", 2)
    } yield (count, jvm)

  /** Part 4: a manager over a cleared store. A failed `clear()` is returned, not ignored. */
  private def managerContext(store: SQLiteMemoryStore): Result[String] =
    for {
      _ <- store.clear()
      manager = SimpleMemoryManager.withStore(store, MemoryManagerConfig(defaultImportance = 0.5))
      m1 <- manager.recordKnowledge(
        "llm4s is a Scala library for building LLM applications",
        "readme",
        Map("version" -> "0.1")
      )
      m2 <- m1.recordKnowledge(
        "llm4s supports OpenAI, Anthropic, and Ollama providers",
        "readme",
        Map("section" -> "providers")
      )
      m3      <- m2.recordUserFact("Prefers functional programming style", Some("user-1"), None)
      context <- m3.getRelevantContext("Tell me about llm4s")
    } yield context

  /**
   * Runs the four parts against the database file at `dbPath` and returns what they found. The first failure is
   * returned. The file is deleted whatever happens, so the caller leaves nothing behind.
   */
  private[samples] def run(dbPath: Path): Result[Summary] =
    try runParts(dbPath)
    finally {
      logger.info("--- Cleanup ---")
      Files.deleteIfExists(dbPath)
      logger.info("Deleted temporary database: {}", dbPath)
    }

  private def runParts(dbPath: Path): Result[Summary] =
    for {
      populated <- withStore(dbPath)(populateAndQuery)
      recovered <- withStore(dbPath)(recover)
      context   <- withStore(dbPath)(managerContext)
    } yield Summary(
      stored = populated._1,
      byType = populated._2,
      functionalSearch = populated._3,
      knowledge = populated._4,
      scalaFacts = populated._5,
      recovered = recovered._1,
      jvmSearch = recovered._2,
      context = context
    )

  def main(args: Array[String]): Unit = {
    logger.info("=" * 60)
    logger.info("SQLite Memory Store Example")
    logger.info("=" * 60)

    // Create a temporary database file
    val dbPath: Path = Files.createTempFile("llm4s-memory-", ".db")
    logger.info("Database location: {}", dbPath)

    // `run` deletes the file whatever it returns or throws.
    run(dbPath) match {
      case Left(error) =>
        logger.error("SQLite memory example failed: {}", error)
        System.exit(1)

      case Right(summary) =>
        logger.info("--- Part 1: Creating and Populating Store ---")
        logger.info("Total memories stored: {}", summary.stored)

        logger.info("--- Part 2: Querying Memories ---")
        logger.info("Searching for 'functional programming'...")
        summary.functionalSearch.foreach(scored =>
          logger.info("  Score: {} - {}...", scored.score, scored.memory.content.take(60))
        )
        logger.info("Knowledge memories:")
        summary.knowledge.foreach(content => logger.info("  - {}...", content.take(60)))
        logger.info("Scala entity facts:")
        summary.scalaFacts.foreach(content => logger.info("  - {}", content))

        logger.info("--- Part 3: Demonstrating Persistence ---")
        logger.info("Memories recovered from disk: {}", summary.recovered)
        logger.info("Searching recovered memories for 'JVM'...")
        summary.jvmSearch.foreach(scored =>
          logger.info("  Score: {} - {}...", scored.score, scored.memory.content.take(60))
        )

        logger.info("--- Part 4: Using with SimpleMemoryManager ---")
        logger.info("Relevant context for 'Tell me about llm4s':")
        logger.info("  {}", summary.context)

        logger.info("=" * 60)
        logger.info("SQLite Memory Example Complete!")
        logger.info("=" * 60)
    }
  }
}
