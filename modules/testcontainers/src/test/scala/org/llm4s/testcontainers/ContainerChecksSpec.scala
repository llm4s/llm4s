package org.llm4s.testcontainers

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class ContainerChecksSpec extends AnyFlatSpec with Matchers {

  "requireToken" should "accept valid identifiers and reject blank or whitespace values" in {
    ContainerChecks.requireToken("index", "llm4s-vectors") shouldBe "llm4s-vectors"

    an[IllegalArgumentException] should be thrownBy ContainerChecks.requireToken("index", "")
    an[IllegalArgumentException] should be thrownBy ContainerChecks.requireToken("index", "   ")
    an[IllegalArgumentException] should be thrownBy ContainerChecks.requireToken("index", null)
    an[IllegalArgumentException] should be thrownBy ContainerChecks.requireToken("index", "bad name")
    an[IllegalArgumentException] should be thrownBy ContainerChecks.requireToken("index", "bad\nname")
  }

  "requireNonBlank" should "trim valid values and reject null or blank strings" in {
    ContainerChecks.requireNonBlank("table", "  vectors  ") shouldBe "vectors"
    an[IllegalArgumentException] should be thrownBy ContainerChecks.requireNonBlank("table", "")
    an[IllegalArgumentException] should be thrownBy ContainerChecks.requireNonBlank("table", "  ")
    an[IllegalArgumentException] should be thrownBy ContainerChecks.requireNonBlank("table", null)
  }

  "parseImage" should "keep the default repository and mark mirrors compatible" in {
    val same = ContainerChecks.parseImage("ollama/ollama:0.40.15", "ollama/ollama")
    same.getUnversionedPart shouldBe "ollama/ollama"
    same.getVersionPart shouldBe "0.40.15"

    val mirror = ContainerChecks.parseImage("registry.example.com/ollama:custom", "ollama/ollama")
    noException should be thrownBy mirror.assertCompatibleWith(
      org.testcontainers.utility.DockerImageName.parse("ollama/ollama")
    )
  }

  it should "reject blank, whitespace-containing and malformed image tags" in {
    an[IllegalArgumentException] should be thrownBy ContainerChecks.parseImage("", "ollama/ollama")
    an[IllegalArgumentException] should be thrownBy ContainerChecks.parseImage("ollama/ollama:bad tag", "ollama/ollama")
    an[IllegalArgumentException] should be thrownBy ContainerChecks.parseImage("INVALID::IMAGE", "ollama/ollama")
  }

  "requireRunning" should "pass when running and fail clearly when stopped" in {
    noException should be thrownBy ContainerChecks.requireRunning("MyContainer", running = true)

    val ex = the[IllegalStateException] thrownBy ContainerChecks.requireRunning("MyContainer", running = false)
    ex.getMessage should include("MyContainer")
    ex.getMessage should include("start()")
  }
}
