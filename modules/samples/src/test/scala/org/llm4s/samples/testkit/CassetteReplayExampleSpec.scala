package org.llm4s.samples.testkit

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.file.Files

class CassetteReplayExampleSpec extends AnyFlatSpec with Matchers {

  private val summary = CassetteReplayExample.run().fold(error => fail(error.formatted), identity)

  "CassetteReplayExample" should "replay the recorded answer" in {
    summary.recorded shouldBe "Paris"
    summary.replayed shouldBe summary.recorded
  }

  it should "call the fake provider only once, to record" in {
    summary.liveCalls shouldBe 1
  }

  it should "refuse a changed request and name the field" in {
    summary.mismatch should include("$.temperature")
  }

  it should "not save the real key in the cassette" in {
    summary.cassetteText should include("/chat/completions")
    (summary.cassetteText should not).include(CassetteReplayExample.RealKey)
  }

  it should "delete the cassette and its folder" in {
    Files.exists(summary.cassettePath.getParent) shouldBe false
  }
}
