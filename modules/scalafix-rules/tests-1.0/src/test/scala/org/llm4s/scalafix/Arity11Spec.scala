package org.llm4s.scalafix

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * The 1.1.0 arities [[Llm4sMigrateFrom_1_0]] reads beside 1.0.0's. The testkit's input is compiled against 1.0.0, whose
 * `Suspension` has five fields, so a pattern of 1.1.0's six cannot be one of its cases.
 */
class Arity11Spec extends AnyFlatSpec with Matchers {
  import PositionalPatternsGainFields.{ arity10, arity11, gained, since05 }

  "The 1.0 and 1.1 maps" should "widen a Suspension pattern of either release to the current one" in {
    val maps = List(arity10, arity11)
    gained(maps, "org/llm4s/agent/Suspension", 5) shouldBe Some(2)
    gained(maps, "org/llm4s/agent/Suspension", 6) shouldBe Some(1)
    gained(maps, "org/llm4s/agent/Suspension", 7) shouldBe None
    gained(maps, "org/llm4s/vectorstore/PgKeywordIndex.Config", 9) shouldBe Some(1)
    gained(maps, "org/llm4s/mcp/MCPServerOptions", 10) shouldBe Some(1)
    gained(maps, "org/llm4s/rag/RAGConfig", 34) shouldBe Some(2)
    gained(maps, "org/llm4s/mcp/MCPServerConfig", 6) shouldBe Some(1)
  }

  it should "widen an OpenTelemetryConfig pattern, whose arity 1.0.0 and 1.1.0 share" in {
    val maps = List(arity10, arity11)
    gained(maps, "org/llm4s/llmconnect/config/OpenTelemetryConfig", 4) shouldBe Some(1)
    gained(maps, "org/llm4s/llmconnect/config/OpenTelemetryConfig", 5) shouldBe None
  }

  it should "widen a pattern of a type 1.1.0 was the first to have" in {
    gained(List(arity10, arity11), "org/llm4s/agent/agui/AguiInput", 8) shouldBe Some(2)
    gained(List(arity10, arity11), "org/llm4s/agent/agui/AguiOptions", 10) shouldBe Some(2)
    gained(List(arity10, arity11), "org/llm4s/rag/RAGAnswerContext", 4) shouldBe Some(1)
  }

  it should "never both match a pattern" in {
    arity11.foreach { case (owner, (before, _)) => arity10.get(owner).map(_._1) should not be Some(before) }
  }

  "Every umbrella's maps" should "widen an OllamaConfig pattern of its release (#4570)" in {
    val ollama = "org/llm4s/llmconnect/config/OllamaConfig"
    gained(since05, ollama, 5) shouldBe Some(2)
    gained(since05, ollama, 6) shouldBe Some(1)
    gained(List(arity10, arity11), ollama, 6) shouldBe Some(1)
    gained(List(arity10, arity11), ollama, 7) shouldBe None
  }
}
