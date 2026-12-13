package org.llm4s.samples.agent

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class OfflineContextWindowExampleSpec extends AnyFlatSpec with Matchers {
  import OfflineContextWindowExample.*

  private val figures = OfflineContextWindowExample.run().fold(error => fail(error.formatted), identity)

  // Eight turns, each a user message and the model's answer.
  private val turns = 1 + FollowUps.size

  "OfflineContextWindowExample" should "run each of the three strategies" in {
    figures.map(_.strategy) shouldBe Strategies.map(_._1)
  }

  it should "store every message of the conversation in the thread" in {
    figures.foreach(f => withClue(f.strategy)(f.stored shouldBe 2 * turns))
  }

  it should "send the last model call no more than the window holds" in {
    figures.foreach(f => withClue(f.strategy)(f.sent should be <= MaxMessages))
  }

  it should "send the last user message of the conversation" in {
    figures.foreach(f => withClue(f.strategy)(f.userMessages.lastOption shouldBe FollowUps.lastOption))
  }

  private def figuresFor(strategy: String): WindowFigures =
    figures.find(_.strategy == strategy).getOrElse(fail(s"no run for $strategy"))

  it should "drop the oldest turns under OldestFirst" in {
    figuresFor("OldestFirst").userMessages should not contain First
  }

  it should "keep the first turn and drop the middle under MiddleOut" in {
    val sent = figuresFor("MiddleOut").userMessages
    sent.headOption shouldBe Some(First)
    sent should not contain FollowUps(2)
  }

  it should "send only the last two turns under RecentTurnsOnly(2)" in {
    figuresFor("RecentTurnsOnly(2)").userMessages shouldBe FollowUps.takeRight(2)
  }
}
