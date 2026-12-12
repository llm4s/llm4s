package org.llm4s.samples.harness

import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class InstructionMemoryOfflineExampleSpec extends AnyFlatSpec with Matchers with EitherValues {
  "InstructionMemoryOfflineExample" should "send the files in priority order and skip the missing file" in {
    val prompt = InstructionMemoryOfflineExample.run().value.full
    prompt should include("## /user/AGENTS.md\nAnswer in British English.")
    prompt should include("## /project/AGENTS.md\nThis project uses Scala 3; never suggest Scala 2 syntax.")
    prompt.indexOf("/user/AGENTS.md") should be < prompt.indexOf("/project/AGENTS.md")
    (prompt should not).include("/missing/AGENTS.md")
  }

  it should "keep the start of the long file and mark where it was cut" in {
    val prompt = InstructionMemoryOfflineExample.run().value.limited
    prompt should include("## /project/AGENTS.md\nThis project uses Scala 3")
    prompt should include("[cut: this file is over 24 tokens]")
    (prompt should not).include("End of project instructions.")
  }
}
