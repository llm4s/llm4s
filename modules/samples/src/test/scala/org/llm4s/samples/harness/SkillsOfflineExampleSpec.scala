package org.llm4s.samples.harness

import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class SkillsOfflineExampleSpec extends AnyFlatSpec with Matchers with EitherValues {
  "SkillsOfflineExample" should "advertise only valid skills and load the selected body on demand" in {
    val result = SkillsOfflineExample.run().value
    result.prompt should include("release-notes: Write release notes. (/skills/release-notes/SKILL.md)")
    result.prompt should include("sql-review: Review a query. (/skills/sql-review/SKILL.md)")
    (result.prompt should not).include("/skills/broken/")
    (result.prompt should not).include("wrong-name")
    (result.prompt should not).include("Start with the word Added")
    result.toolResult should include("Start with the word Added and use one sentence.")
    (result.toolResult should not).include("Check the query plan.")
    result.answer shouldBe "Added CSV export."
  }
}
