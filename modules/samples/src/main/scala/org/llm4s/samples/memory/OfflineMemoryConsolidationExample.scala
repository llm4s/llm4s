package org.llm4s.samples.memory

import org.llm4s.agent.memory._
import org.llm4s.llmconnect.model.{ AssistantMessage, UserMessage }
import org.llm4s.samples.cookbook.ScriptedClient
import org.llm4s.types.Result

import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * Consolidates old user facts with `LLMMemoryManager` and a scripted model, so it runs offline: the same output every
 * time, with no API key or network access.
 *
 * Four old facts about `user-1` are merged into one summary that keeps `user-1`'s scope and provenance. The two old
 * facts of `user-2` (fewer than `minCount`) and the one recent fact of `user-1` are left as they were. The sample
 * prints the manager's stats before and after, the memories, the summary's provenance metadata, and the prompt the
 * model was sent, which holds the memories as fenced data.
 *
 * Run with:
 * {{{
 * sbt "samples/runMain org.llm4s.samples.memory.OfflineMemoryConsolidationExample"
 * }}}
 *
 * `MemoryConsolidationExample` is the same flow against a real provider.
 */
object OfflineMemoryConsolidationExample {

  /** Groups with at least this many old memories are consolidated. */
  val MinCount: Int = 3

  /** The summary the scripted model returns for the consolidation prompt. */
  val ScriptedSummary: String =
    "user-1 is an expert Scala developer in San Francisco who works in fintech and prefers functional programming."

  /** The memories before and after consolidation, with the stats of each and the prompts the model was sent. */
  final case class Report(
    minCount: Int,
    statsBefore: MemoryStats,
    statsAfter: MemoryStats,
    before: Vector[Memory],
    after: Vector[Memory],
    prompts: Vector[String]
  ) {

    /** The consolidation summaries among the memories after consolidation. */
    def summaries: Vector[Memory] = after.filter(ConsolidationProvenance.isSummary)
  }

  // A fixed clock keeps the timestamps, and so the output, the same on every run.
  private val Now       = Instant.parse("2026-01-15T12:00:00Z")
  private val OlderThan = Now.minus(1, ChronoUnit.DAYS)

  private def fact(id: String, userId: String, content: String, daysOld: Long): Memory =
    Memory
      .userFact(content, Some(userId))
      .copy(id = MemoryId(id), timestamp = Now.minus(daysOld, ChronoUnit.DAYS))

  /** Four old facts for `user-1` and two for `user-2`, then one fact for `user-1` from today. */
  val Facts: Vector[Memory] = Vector(
    fact("u1-expert", "user-1", "Expert Scala developer", daysOld = 5),
    fact("u1-style", "user-1", "Prefers functional programming style", daysOld = 4),
    fact("u1-industry", "user-1", "Works in fintech industry", daysOld = 3),
    fact("u1-city", "user-1", "Based in San Francisco", daysOld = 3),
    fact("u2-language", "user-2", "Prefers Python for data work", daysOld = 2),
    fact("u2-city", "user-2", "Based in Berlin", daysOld = 2),
    fact("u1-today", "user-1", "Is preparing a talk on memory consolidation", daysOld = 0)
  )

  private def allMemories(manager: MemoryManager): Result[Vector[Memory]] =
    manager.store.recall(MemoryFilter.All, 100).map(_.sortBy(m => (m.timestamp, m.id.value)).toVector)

  def run(minCount: Int = MinCount): Result[Report] = {
    val client = new ScriptedClient((_, _) => Right(AssistantMessage(ScriptedSummary)))
    for {
      store <- InMemoryStore.empty.storeAll(Facts)
      manager = LLMMemoryManager.withDefaults(store, client)
      statsBefore  <- manager.stats
      before       <- allMemories(manager)
      consolidated <- manager.consolidateMemories(olderThan = OlderThan, minCount = minCount)
      statsAfter   <- consolidated.stats
      after        <- allMemories(consolidated)
    } yield Report(
      minCount,
      statsBefore,
      statsAfter,
      before,
      after,
      client.calls.flatMap { case (conversation, _) =>
        conversation.messages.collect { case user: UserMessage => user.content }
      }
    )
  }

  private def renderStats(stats: MemoryStats): String = {
    val byType = stats.byType.toSeq.map { case (memoryType, count) => s"${memoryType.name}: $count" }.sorted
    s"${stats.totalMemories} memories (${byType.mkString(", ")})"
  }

  private def renderMemory(memory: Memory): String =
    s"  [${memory.getMetadata("user_id").getOrElse("-")}] ${memory.timestamp} ${memory.content}"

  /** The provenance the summary carries. `consolidated_at` is left out: it is the wall-clock time of the run. */
  private def renderProvenance(summary: Memory): String = {
    def value(key: String): String = summary.getMetadata(key).getOrElse("-")
    val originalIds                = value(ConsolidationProvenance.OriginalIds).split(',').sorted.mkString(", ")
    Seq(
      s"  user_id: ${value("user_id")}",
      s"  ${ConsolidationProvenance.ConsolidatedFrom}: ${value(ConsolidationProvenance.ConsolidatedFrom)}",
      s"  ${ConsolidationProvenance.OriginalIds}: $originalIds",
      s"  ${ConsolidationProvenance.ConsolidationMethod}: ${value(ConsolidationProvenance.ConsolidationMethod)}",
      s"  ${ConsolidationProvenance.Version}: ${value(ConsolidationProvenance.Version)}"
    ).mkString("\n")
  }

  /** The text the sample prints. It holds nothing from the wall clock or a random id, so it is the same every run. */
  def render(report: Report): String = {
    val summaries = report.summaries
    Seq(
      s"Consolidating memories older than $OlderThan with minCount = ${report.minCount}",
      "",
      s"Before: ${renderStats(report.statsBefore)}",
      report.before.map(renderMemory).mkString("\n"),
      "",
      s"After: ${renderStats(report.statsAfter)}",
      report.after
        .map(m => if (ConsolidationProvenance.isSummary(m)) renderMemory(m) + "  <- summary" else renderMemory(m))
        .mkString("\n"),
      "",
      if (summaries.isEmpty) "No summary was written: no group reached minCount."
      else summaries.map(s => s"Summary provenance:\n${renderProvenance(s)}").mkString("\n"),
      "",
      s"Model calls: ${report.prompts.size}",
      report.prompts.map(prompt => s"Prompt:\n${prompt.linesIterator.map("  " + _).mkString("\n")}").mkString("\n")
    ).mkString("\n")
  }

  def main(args: Array[String]): Unit =
    run() match {
      case Right(report) => println(render(report))
      case Left(error) =>
        println(s"Offline memory consolidation example failed: ${error.formatted}")
        sys.exit(1)
    }
}
