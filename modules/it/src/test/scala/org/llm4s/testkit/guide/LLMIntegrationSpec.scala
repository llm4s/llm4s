package org.llm4s.testkit.guide

import org.llm4s.it.Tier
import org.llm4s.it.tags.Ollama

/*
 * The integration test of docs/guide/testing-with-the-testkit.md ("Integration tests against a local model"), run by
 * `sbt testOllama` against the CI job's Ollama with qwen2.5:0.5b. Its client comes from the guide's `ollama-test`
 * section, in this module's src/test/resources/application.conf.
 *
 * The page shows this file as one block. Every region between `// guide-block` and `// end-guide-block` must be
 * part of that block as written (GuideMirror, checked by TestingWithTestkitGuideSpec in llm4s-samples). Only the
 * lines outside the regions differ: the `@Ollama` tier tag, and `Tier.require` where the page has `assume`, so that
 * the CI job, which sets LLM4S_IT_STRICT=true, fails rather than skips when Ollama is missing.
 */
// guide-block
import org.llm4s.config.Llm4sConfig
import org.llm4s.llmconnect.LLMConnect
import org.llm4s.llmconnect.model._
import org.llm4s.model.ModelRegistryService
import org.scalatest.Tag
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import java.net.URI
import scala.collection.mutable.ArrayBuffer
import scala.io.Source
import scala.util.{ Try, Using }

object LiveModel extends Tag("LiveModel")
// end-guide-block

@Ollama
// guide-block
class LLMIntegrationSpec extends AnyFlatSpec with Matchers {

  // Run only where an Ollama server answers and has the model
  private lazy val ollamaReady: Boolean =
    Try {
      val connection = URI.create("http://localhost:11434/api/tags").toURL.openConnection()
      connection.setConnectTimeout(1000)
      Using.resource(Source.fromInputStream(connection.getInputStream))(_.mkString).contains("qwen2.5:0.5b")
    }.getOrElse(false)

  private def client = for {
    config   <- Llm4sConfig.defaultProvider()
    registry <- Llm4sConfig.modelRegistryService()
    given ModelRegistryService = registry
    client <- LLMConnect.getClient(config)
  } yield client

  "LLMClient" should "complete a basic request" taggedAs LiveModel in {
    // end-guide-block
    Tier.require(ollamaReady, "Ollama with qwen2.5:0.5b not available")
    // guide-block
    val reply = client.flatMap(_.complete(Conversation(Seq(UserMessage("Say hello in one word")))))

    reply.map(_.content.trim.nonEmpty) shouldBe Right(true)
  }

  it should "stream a reply to its end" taggedAs LiveModel in {
    // end-guide-block
    Tier.require(ollamaReady, "Ollama with qwen2.5:0.5b not available")
    // guide-block
    val chunks = ArrayBuffer.empty[StreamedChunk]
    val reply  = client.flatMap(_.streamComplete(Conversation(Seq(UserMessage("Count: 1, 2, 3"))))(chunks += _))

    reply.isRight shouldBe true
    chunks should not be empty
    chunks.last.finishReason should not be empty
  }
}
// end-guide-block
