package org.llm4s.samples.harness

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.io.{ ByteArrayOutputStream, PrintStream }
import java.nio.charset.StandardCharsets.UTF_8
import scala.util.Using

class DeepResearchExampleOfflineSpec extends AnyFlatSpec with Matchers {
  "DeepResearchExample --offline" should "stop, recover and print the scripted report" in {
    val buffer = new ByteArrayOutputStream()
    Using.resource(new PrintStream(buffer, true, UTF_8)) { out =>
      Console.withOut(out)(DeepResearchExample.main(Array("--offline")))
    }

    val output = buffer.toString(UTF_8).replace("\r\n", "\n")
    output should include("--- process 1 stopped (")
    output should include("--- process 2: the same file, a fresh runtime ---")
    output should include("Recovered: Completed(")
    val fileSections = output.stripSuffix("\n").split("\n\n== ").drop(1).toVector
    fileSections should contain(s"${DeepResearch.ReportPath} ==\n${ResearchModel.Report}")
  }
}
