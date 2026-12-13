package org.llm4s.samples.guardrails

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.Locale

class OfflineToolGuardrailExampleSpec extends AnyFlatSpec with Matchers {
  import OfflineToolGuardrailExample.{
    Answer,
    BlockedPage,
    CardNumber,
    CardPage,
    FetchRun,
    InjectedText,
    InjectionPage
  }

  private val runs = OfflineToolGuardrailExample.run().fold(error => fail(error.formatted), identity)

  private def runFor(url: String): FetchRun = runs.find(_.url == url).getOrElse(fail(s"no run for $url"))

  "OfflineToolGuardrailExample" should "store the card page with its digits masked" in {
    val stored = runFor(CardPage).toolMessage
    stored should include("#### #### #### ####")
    (stored should not).include(CardNumber)
    stored.exists(_.isDigit) shouldBe false
  }

  it should "replace the injected page with a refusal" in {
    val stored = runFor(InjectionPage).toolMessage
    stored should include("refused by a guardrail")
    (stored should not).include(InjectedText)
    (stored.toLowerCase(Locale.ROOT) should not).include("ignore previous instructions")
  }

  it should "refuse the blocked URL before the tool runs" in {
    val blocked = runFor(BlockedPage)
    blocked.toolRuns shouldBe 0
    blocked.toolMessage should include("refused by a guardrail over its arguments")
  }

  it should "run the tool once for each page that was allowed" in {
    runFor(CardPage).toolRuns shouldBe 1
    runFor(InjectionPage).toolRuns shouldBe 1
  }

  it should "end all three runs with the scripted answer" in {
    runs.map(_.answer) shouldBe Vector.fill(3)(Answer)
  }
}
