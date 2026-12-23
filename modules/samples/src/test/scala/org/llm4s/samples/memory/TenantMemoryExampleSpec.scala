package org.llm4s.samples.memory

import org.scalatest.{ EitherValues, OptionValues }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class TenantMemoryExampleSpec extends AnyFlatSpec with Matchers with EitherValues with OptionValues {

  "TenantMemoryExample" should "share recall across Alice's threads without leaking it to Bob" in {
    val turns = TenantMemoryExample.run().value

    turns.map(turn => (turn.tenant, turn.thread)) shouldBe Vector(
      ("alice", "thread-a"),
      ("alice", "thread-b"),
      ("bob", "thread-c")
    )
    turns should have size 3

    // The captured prompts, rather than the scripted answers, prove what each model call actually received.
    turns(0).recalledSystemPrompt shouldBe None

    val aliceSecondThread = turns(1).recalledSystemPrompt.value
    aliceSecondThread should include("Relevant memories from earlier conversations of this tenant")
    aliceSecondThread should include("My favourite colour is teal")

    // Running Bob's turn under Alice instead makes this assertion fail: her teal fact reaches that prompt too.
    val bobPrompt = turns(2).recalledSystemPrompt.getOrElse("")
    (bobPrompt should not).include("teal")
    turns(2).recalledSystemPrompt shouldBe None
  }
}
