package org.llm4s.samples.memory

import org.llm4s.agent.memory.{ ConsolidationProvenance, MemoryId, MemoryType }
import org.scalatest.{ EitherValues, LoneElement, OptionValues }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class OfflineMemoryConsolidationExampleSpec
    extends AnyFlatSpec
    with Matchers
    with EitherValues
    with LoneElement
    with OptionValues {

  private val Example = OfflineMemoryConsolidationExample

  private def userOf(memory: org.llm4s.agent.memory.Memory): Option[String] = memory.getMetadata("user_id")

  "OfflineMemoryConsolidationExample" should "merge the first user's four old facts into one summary" in {
    val report = Example.run().value

    report.before should have size 7
    report.statsBefore.totalMemories shouldBe 7
    report.after should have size 4
    report.statsAfter.totalMemories shouldBe 4

    val summary = report.summaries.loneElement
    summary.memoryType shouldBe MemoryType.UserFact
    summary.content shouldBe Example.ScriptedSummary
    userOf(summary) shouldBe Some("user-1")
    summary.getMetadata(ConsolidationProvenance.ConsolidatedFrom) shouldBe Some("4")
    summary.getMetadata(ConsolidationProvenance.ConsolidationMethod) shouldBe Some(ConsolidationProvenance.LlmSummary)
    summary.getMetadata(ConsolidationProvenance.OriginalIds).value.split(',').toSet shouldBe
      Set("u1-expert", "u1-style", "u1-industry", "u1-city")

    // the four sources are gone, replaced by the summary
    report.after.map(_.id.value).intersect(Seq("u1-expert", "u1-style", "u1-industry", "u1-city")) shouldBe empty
  }

  it should "leave the second user's facts and the recent fact unchanged" in {
    val report = Example.run().value

    val secondUserBefore = report.before.filter(m => userOf(m).contains("user-2"))
    secondUserBefore should have size 2
    report.after.filter(m => userOf(m).contains("user-2")) shouldBe secondUserBefore

    val recent = report.before.filter(_.id == MemoryId("u1-today"))
    recent should have size 1
    report.after.filter(_.id == MemoryId("u1-today")) shouldBe recent
  }

  it should "call the model once, with the summarised memories fenced as data" in {
    val report = Example.run().value

    val prompt = report.prompts.loneElement
    prompt should include("<untrusted>")
    prompt should include("</untrusted>")
    val fenced = prompt.substring(prompt.indexOf("<untrusted>"), prompt.indexOf("</untrusted>"))
    Seq(
      "Expert Scala developer",
      "Prefers functional programming style",
      "Works in fintech industry",
      "Based in San Francisco"
    ).foreach(content => fenced should include(content))
    // user-2's facts and today's fact are not in the prompt
    (fenced should not).include("Berlin")
    (fenced should not).include("Python")
    (fenced should not).include("talk on memory consolidation")
  }

  it should "consolidate nothing when minCount is 5" in {
    val report = Example.run(minCount = 5).value

    report.summaries shouldBe empty
    report.after shouldBe report.before
    report.statsAfter.totalMemories shouldBe 7
    report.prompts shouldBe empty
  }

  it should "print the same output on every run" in {
    Example.render(Example.run().value) shouldBe Example.render(Example.run().value)
  }
}
