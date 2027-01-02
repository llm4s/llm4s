package org.llm4s.samples.memory

import org.llm4s.agent.memory.MemoryType
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import java.nio.file.Files

class SQLiteMemoryExampleSpec extends AnyFunSuite with Matchers {

  private def withRun[A](check: SQLiteMemoryExample.Summary => A): A = {
    val dbPath = Files.createTempFile("llm4s-memory-spec-", ".db")
    try {
      val summary = SQLiteMemoryExample.run(dbPath).fold(error => fail(error.formatted), identity)
      Files.exists(dbPath) shouldBe false
      check(summary)
    } finally Files.deleteIfExists(dbPath)
  }

  test("the example stores seven memories: three knowledge, two entity and two conversation") {
    withRun { summary =>
      summary.stored shouldBe 7L
      summary.byType(MemoryType.Knowledge) shouldBe 3L
      summary.byType(MemoryType.Entity) shouldBe 2L
      summary.byType(MemoryType.Conversation) shouldBe 2L
      summary.knowledge should have size 3
      summary.scalaFacts should contain theSameElementsAs Seq("Created by Martin Odersky", "First released in 2004")
    }
  }

  test("the full-text search for 'functional programming' finds the fp-guide memory") {
    withRun { summary =>
      summary.functionalSearch.map(_.memory.content) should contain(
        "Functional programming emphasizes immutability and pure functions without side effects."
      )
    }
  }

  test("the reopened store holds every memory written before it was closed") {
    withRun { summary =>
      summary.recovered shouldBe summary.stored
      summary.jvmSearch.map(_.memory.content).exists(_.contains("JVM")) shouldBe true
    }
  }

  test("the context of Part 4 is about llm4s and holds none of the cleared memories") {
    withRun { summary =>
      summary.context should include("llm4s")
      summary.context should not include "Martin Odersky"
      summary.context should not include "fp-guide"
    }
  }
}
