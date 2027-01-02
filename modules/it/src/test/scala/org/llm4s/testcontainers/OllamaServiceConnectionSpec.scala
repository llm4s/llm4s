package org.llm4s.testcontainers

import org.llm4s.it.tags.Docker
import org.scalatest.flatspec.AnyFlatSpec

/**
 * Executes [[OllamaServiceConnectionTest]] via the JUnit Platform Launcher in the `@Docker` CI tier, verifying
 * Spring Boot `@ServiceConnection` end-to-end against a real [[OllamaLlm4sContainer]].
 */
@Docker
class OllamaServiceConnectionSpec extends AnyFlatSpec {

  "Spring Boot @ServiceConnection" should "configure JLlmClient from a real OllamaLlm4sContainer and complete a prompt" in {
    ContainerTestGate.requireDocker()
    JUnit5Launcher.runSingleTest(classOf[OllamaServiceConnectionTest])
  }
}
