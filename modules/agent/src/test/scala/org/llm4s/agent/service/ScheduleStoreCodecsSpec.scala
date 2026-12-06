package org.llm4s.agent.service

import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * A firing's outcome as the SQL schedule stores keep it (`outcome_json`, #2446): the stored text is pinned here, since
 * rows written by one build are read by the next.
 */
class ScheduleStoreCodecsSpec extends AnyFlatSpec with Matchers with EitherValues {

  "A firing's stored outcome" should "write each kind as pinned JSON, the entry id as a decimal string" in {
    ScheduleStore.outcomeJson(FiringOutcome.Submitted(EntryId.unsafe(42L))) shouldBe
      """{"kind":"submitted","entryId":"42"}"""
    ScheduleStore.outcomeJson(FiringOutcome.SkippedBusy) shouldBe """{"kind":"skippedBusy"}"""
    ScheduleStore.outcomeJson(FiringOutcome.SkippedMissed) shouldBe """{"kind":"skippedMissed"}"""
    ScheduleStore.outcomeJson(FiringOutcome.Abandoned) shouldBe """{"kind":"abandoned"}"""
    ScheduleStore.outcomeJson(FiringOutcome.Refused("café \"x\"")) shouldBe
      "{\"kind\":\"refused\",\"message\":\"caf\\u00e9 \\\"x\\\"\"}"
  }

  it should "read back every entry id exactly, past the 2^53 a JSON number keeps" in {
    Vector(1L, (1L << 53) + 1L, Long.MaxValue).foreach { id =>
      val outcome = FiringOutcome.Submitted(EntryId.unsafe(id))
      val text    = ScheduleStore.outcomeJson(outcome)
      text should include(s""""entryId":"$id"""")
      ScheduleStore.outcomeOf(text).value shouldBe outcome
    }
    Vector(FiringOutcome.SkippedBusy, FiringOutcome.SkippedMissed, FiringOutcome.Abandoned, FiringOutcome.Refused("no"))
      .foreach(o => ScheduleStore.outcomeOf(ScheduleStore.outcomeJson(o)).value shouldBe o)
  }

  it should "refuse a submitted outcome whose entry id is not a positive decimal string" in {
    Vector(
      """{"kind":"submitted","entryId":42}""",
      """{"kind":"submitted","entryId":"0"}""",
      """{"kind":"submitted","entryId":"-3"}""",
      """{"kind":"submitted","entryId":"4.2"}""",
      """{"kind":"submitted","entryId":"9223372036854775808"}""",
      """{"kind":"submitted"}"""
    ).foreach(text => withClue(text)(ScheduleStore.outcomeOf(text).isLeft shouldBe true))
  }
}
