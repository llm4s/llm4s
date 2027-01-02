package org.llm4s.samples.memory

import org.llm4s.agent.memory._
import org.slf4j.LoggerFactory
import org.llm4s.types.Result

/**
 * Example demonstrating basic memory system usage.
 *
 * This example shows how to:
 * - Create a memory manager
 * - Store different types of memories (user facts, entities, knowledge)
 * - Recall memories with filters
 * - Search memories by keyword
 *
 * No external dependencies required - runs entirely in-memory.
 */
object BasicMemoryExample {

  private val logger = LoggerFactory.getLogger(getClass)

  /** What the example stored and recalled, so a test can check it without reading the log. */
  private[samples] final case class Summary(
    stats: MemoryStats,
    userFacts: Seq[String],
    entityFacts: Seq[String],
    importantFacts: Seq[String],
    userFactsOrKnowledgeCount: Int,
    scalaJvmResults: Seq[ScoredMemory],
    functionalProgrammingResults: Seq[ScoredMemory],
    entityContext: String,
    userContext: String,
    relevantContext: String
  )

  private[samples] val UserId    = "user-123"
  private[samples] val EntityKey = EntityId.fromName("Scala Programming")

  /** Stores the memories, recalls and searches them, and returns what it found; the first failure is returned. */
  private[samples] def run(): Result[Summary] =
    for {
      m1 <- SimpleMemoryManager.empty.recordUserFact("Prefers Scala over Java", Some(UserId), Some(0.9))
      m2 <- m1.recordUserFact("Works in fintech industry", Some(UserId), Some(0.8))
      m3 <- m2.recordUserFact("Based in San Francisco", Some(UserId), Some(0.7))

      m4 <- m3.recordEntityFact(EntityKey, "Scala", "Created by Martin Odersky in 2004", "technology", Some(0.9))
      m5 <- m4.recordEntityFact(EntityKey, "Scala", "Runs on the JVM", "technology", Some(0.8))
      m6 <- m5.recordEntityFact(EntityKey, "Scala", "Supports both OOP and FP paradigms", "technology", Some(0.9))

      m7 <- m6.recordKnowledge(
        "Functional programming emphasizes immutability and pure functions",
        "docs/fp-intro.md",
        Map("chapter" -> "1", "topic" -> "basics")
      )
      m8 <- m7.recordKnowledge(
        "Scala 3 introduced union types and intersection types",
        "docs/scala3-features.md",
        Map("chapter" -> "2", "topic" -> "types")
      )

      userFacts   <- m8.store.recall(MemoryFilter.userFacts)
      entityFacts <- m8.store.recall(MemoryFilter.entities)
      important   <- m8.store.important(threshold = 0.85)
      combined    <- m8.store.recall(MemoryFilter.userFacts || MemoryFilter.knowledge)

      scalaJvm <- m8.store.search("Scala JVM", 5)
      fp       <- m8.store.search("functional programming", 5)

      entityContext   <- m8.getEntityContext(EntityKey)
      userContext     <- m8.getUserContext(Some(UserId))
      relevantContext <- m8.getRelevantContext("Tell me about Scala and FP", 500)

      stats <- m8.stats
    } yield Summary(
      stats = stats,
      userFacts = userFacts.map(_.content),
      entityFacts = entityFacts.map(_.content),
      importantFacts = important.map(_.content),
      userFactsOrKnowledgeCount = combined.size,
      scalaJvmResults = scalaJvm,
      functionalProgrammingResults = fp,
      entityContext = entityContext,
      userContext = userContext,
      relevantContext = relevantContext
    )

  def main(args: Array[String]): Unit = {
    logger.info("=== Basic Memory System Example ===")

    run() match {
      case Right(summary) =>
        logger.info("Stored 3 user facts, 3 entity facts about Scala and 2 knowledge entries")

        logger.info("User facts ({}):", summary.userFacts.size)
        summary.userFacts.foreach(f => logger.info("  - {}", f))
        logger.info("Entity facts ({}):", summary.entityFacts.size)
        summary.entityFacts.foreach(f => logger.info("  - {}", f))
        logger.info("High importance memories (score >= 0.85): {}", summary.importantFacts.size)
        summary.importantFacts.foreach(f => logger.info("  - {}", f))
        logger.info("User facts OR knowledge: {} memories", summary.userFactsOrKnowledgeCount)

        logger.info("Search results for 'Scala JVM':")
        summary.scalaJvmResults.foreach(sr => logger.info("  Score: {} - {}...", sr.score, sr.memory.content.take(50)))
        logger.info("Search results for 'functional programming':")
        summary.functionalProgrammingResults.foreach(sr =>
          logger.info("  Score: {} - {}...", sr.score, sr.memory.content.take(50))
        )

        logContext("Entity context for 'Scala'", summary.entityContext, 200)
        logContext("User context", summary.userContext, 200)
        logContext("Relevant context for 'Tell me about Scala and FP'", summary.relevantContext, 300)

        val stats = summary.stats
        logger.info(
          """
          |Memory Statistics:
          |  Total memories: {}
          |  By type:
          |{}
          |  Distinct entities: {}
          |  Embedded: {}
          """.stripMargin,
          stats.totalMemories,
          stats.byType.map { case (t, c) => s"    - ${t.name}: $c" }.mkString("\n"),
          stats.entityCount,
          stats.embeddedCount
        )

        logger.info("=" * 50)
        logger.info("Basic memory example completed successfully!")

      case Left(error) =>
        logger.error("Example failed with error: {}", error.message)
    }
  }

  private def logContext(title: String, context: String, limit: Int): Unit = {
    val redacted = SensitiveDataRedactor.redact(context)
    val preview  = if (redacted.length > limit) redacted.take(limit) + "... [truncated]" else redacted
    logger.info("{} (preview, redacted):", title)
    logger.info("{}", if (preview.nonEmpty) preview else "  (none)")
  }
}
