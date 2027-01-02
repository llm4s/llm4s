package org.llm4s.testcontainers

import org.llm4s.it.tags.Docker
import org.scalatest.flatspec.AnyFlatSpec

/** Executes [[OllamaJUnit5Example]] via the JUnit Platform Launcher in the `@Docker` CI tier. */
@Docker
class OllamaJUnit5ExampleSpec extends AnyFlatSpec {

  "OllamaJUnit5Example" should "run through JUnit 5 and complete a prompt with no hand-written config" in {
    ContainerTestGate.requireDocker()
    JUnit5Launcher.runSingleTest(classOf[OllamaJUnit5Example])
  }
}
