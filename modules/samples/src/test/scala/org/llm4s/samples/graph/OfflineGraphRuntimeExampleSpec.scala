package org.llm4s.samples.graph

import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class OfflineGraphRuntimeExampleSpec extends AnyFlatSpec with Matchers with EitherValues {

  private lazy val outcome = OfflineGraphRuntimeExample.run().value

  "OfflineGraphRuntimeExample" should "count the words of both paragraphs and route to short" in {
    outcome.wordCount shouldBe (7 -> "short")
  }

  it should "retry lookup inside the first run until it answers" in {
    outcome.firstRuns shouldBe OfflineGraphRuntimeExample.Failures + 1
    outcome.definition._1 shouldBe "immutable: a value that never changes"
  }

  it should "answer the same input from the cache on the second run, without running lookup" in {
    outcome.secondRuns shouldBe 0
    outcome.definition._2 shouldBe outcome.definition._1
  }

  it should "print the word-count graph as a Mermaid flowchart naming every node" in {
    outcome.mermaid should startWith("flowchart TD")
    Seq("split", "measure", "sum", "long", "short", "measured").foreach(name =>
      outcome.mermaid should include(s"\"$name\"")
    )
  }

  it should "draw the same flowchart every time" in {
    OfflineGraphRuntimeExample.wordCountGraph().value.toMermaid shouldBe outcome.mermaid
  }
}
