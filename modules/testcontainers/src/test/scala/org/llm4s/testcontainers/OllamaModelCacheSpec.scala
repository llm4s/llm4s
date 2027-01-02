package org.llm4s.testcontainers

import org.llm4s.error.{ ConfigurationError, ProcessingError }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.io.IOException

class OllamaModelCacheSpec extends AnyFlatSpec with Matchers {

  "normalizeTag" should "append :latest when no tag is given" in {
    OllamaModelCache.normalizeTag("nomic-embed-text") shouldBe "nomic-embed-text:latest"
    OllamaModelCache.normalizeTag("  llama3  ") shouldBe "llama3:latest"
  }

  it should "keep an explicit tag unchanged" in {
    OllamaModelCache.normalizeTag("qwen2.5:0.5b") shouldBe "qwen2.5:0.5b"
    OllamaModelCache.normalizeTag("localhost:5000/org/model:v1") shouldBe "localhost:5000/org/model:v1"
  }

  it should "append :latest when a registry host has a port but the model has no tag" in {
    OllamaModelCache.normalizeTag("localhost:5000/org/model") shouldBe "localhost:5000/org/model:latest"
  }

  "isModelPresent" should "match an exact model tag" in {
    val json = """{"models":[{"name":"qwen2.5:0.5b","model":"qwen2.5:0.5b"}]}"""
    OllamaModelCache.isModelPresent(json, "qwen2.5:0.5b") shouldBe true
    OllamaModelCache.isModelPresent(json, "qwen2.5:1.5b") shouldBe false
  }

  it should "treat untagged names as :latest" in {
    val json = """{"models":[{"name":"nomic-embed-text:latest"}]}"""
    OllamaModelCache.isModelPresent(json, "nomic-embed-text") shouldBe true
    OllamaModelCache.isModelPresent(json, "nomic-embed-text:latest") shouldBe true
  }

  it should "match via the model field when name is absent" in {
    val json = """{"models":[{"model":"all-minilm:latest"}]}"""
    OllamaModelCache.isModelPresent(json, "all-minilm") shouldBe true
  }

  it should "not falsely match a prefix of another model" in {
    val json = """{"models":[{"name":"llama3.1:8b"}]}"""
    OllamaModelCache.isModelPresent(json, "llama3") shouldBe false
  }

  it should "return false for empty models, missing key or malformed JSON" in {
    OllamaModelCache.isModelPresent("""{"models":[]}""", "qwen2.5:0.5b") shouldBe false
    OllamaModelCache.isModelPresent("""{}""", "qwen2.5:0.5b") shouldBe false
    OllamaModelCache.isModelPresent("not-json", "qwen2.5:0.5b") shouldBe false
    OllamaModelCache.isModelPresent("", "qwen2.5:0.5b") shouldBe false
  }

  "pull" should "succeed when ollama pull exits with code 0" in {
    var captured: Seq[String] = Seq.empty
    val runner: OllamaModelCache.PullRunner = cmd => {
      captured = cmd
      OllamaModelCache.ExecOutcome(0, "success", "")
    }

    OllamaModelCache.pull("qwen2.5:0.5b", runner) shouldBe Right(())
    captured shouldBe Seq("ollama", "pull", "qwen2.5:0.5b")
  }

  it should "reject blank and whitespace-containing model names without running docker exec" in {
    var called = false
    val runner: OllamaModelCache.PullRunner = _ => {
      called = true
      OllamaModelCache.ExecOutcome(0, "", "")
    }

    OllamaModelCache.pull("   ", runner).left.toOption.get shouldBe a[ConfigurationError]
    OllamaModelCache.pull("qwen2.5 0.5b", runner).left.toOption.get shouldBe a[ConfigurationError]
    called shouldBe false
  }

  it should "report non-zero exit codes with stderr, stdout, or a fallback message" in {
    val fromStderr = OllamaModelCache.pull(
      "bad:model",
      _ => OllamaModelCache.ExecOutcome(1, "ignored stdout", "pull model manifest: file does not exist")
    )
    fromStderr.left.toOption.get shouldBe a[ProcessingError]
    fromStderr.left.toOption.get.message should include("bad:model")
    fromStderr.left.toOption.get.message should include("file does not exist")

    val fromStdout = OllamaModelCache.pull(
      "bad:model",
      _ => OllamaModelCache.ExecOutcome(2, "network unreachable", "   ")
    )
    fromStdout.left.toOption.get.message should include("network unreachable")

    val noOutput = OllamaModelCache.pull(
      "bad:model",
      _ => OllamaModelCache.ExecOutcome(3, "", "")
    )
    noOutput.left.toOption.get.message should include("no output from ollama pull")
  }

  it should "map IOException to ProcessingError" in {
    val res = OllamaModelCache.pull("qwen2.5:0.5b", _ => throw new IOException("socket closed"))
    res.left.toOption.get shouldBe a[ProcessingError]
    res.left.toOption.get.message should include("socket closed")
  }

  it should "map InterruptedException to ProcessingError and restore the interrupt flag" in {
    try {
      val res = OllamaModelCache.pull("qwen2.5:0.5b", _ => throw new InterruptedException("stop"))
      res.left.toOption.get shouldBe a[ProcessingError]
      Thread.currentThread().isInterrupted shouldBe true
    } finally Thread.interrupted(): Unit
  }

  it should "map unexpected exceptions to ConfigurationError" in {
    val res = OllamaModelCache.pull("qwen2.5:0.5b", _ => throw new IllegalStateException("docker gone"))
    res.left.toOption.get shouldBe a[ConfigurationError]
    res.left.toOption.get.message should include("docker gone")
  }
}
