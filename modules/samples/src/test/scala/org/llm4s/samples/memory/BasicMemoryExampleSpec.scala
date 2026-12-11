package org.llm4s.samples.memory

import org.llm4s.agent.memory.MemoryType
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

class BasicMemoryExampleSpec extends AnyFunSuite with Matchers {

  private lazy val summary = BasicMemoryExample.run().fold(error => fail(error.formatted), identity)

  test("the example stores three user facts, three entity facts and two knowledge entries") {
    summary.stats.totalMemories shouldBe 8L
    summary.stats.byType(MemoryType.UserFact) shouldBe 3L
    summary.stats.byType(MemoryType.Entity) shouldBe 3L
    summary.stats.byType(MemoryType.Knowledge) shouldBe 2L
  }

  test("the example recalls what it stored, by type and by importance") {
    summary.userFacts should contain theSameElementsAs Seq(
      "Prefers Scala over Java",
      "Works in fintech industry",
      "Based in San Francisco"
    )
    summary.entityFacts should have size 3
    summary.entityFacts should contain("Runs on the JVM")
    summary.importantFacts should not be empty
    summary.userFactsOrKnowledgeCount shouldBe 5
  }

  test("the keyword searches find the matching memories") {
    summary.scalaJvmResults should not be empty
    summary.functionalProgrammingResults.map(_.memory.content) should contain(
      "Functional programming emphasizes immutability and pure functions"
    )
  }

  test("the example builds a non-empty context for the entity and the user") {
    summary.entityContext should not be empty
    summary.userContext should not be empty
    summary.relevantContext should not be empty
  }
}
