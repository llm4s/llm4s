package org.llm4s.samples.guides

import org.llm4s.llmconnect.model._
import org.scalatest.DoNotDiscover
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.collection.mutable.ArrayBuffer

// The page shows these imports as one block: keep them together, in this order.
import org.llm4s.config.Llm4sConfig
import org.llm4s.llmconnect.LLMConnect
import org.llm4s.model.ModelRegistryService
import org.scalatest.Tag
import java.net.URI
import scala.util.Try

/**
 * The integration test of `docs/guide/testing-with-the-testkit.md` ("Integration tests against a local model"),
 * compiled. It is never run here: it needs an Ollama server with `llama3.2`, and `@DoNotDiscover` keeps it out of
 * `sbt test`. `TestingWithTestkitGuideSpec` checks that the page's blocks are line for line in this file.
 */
object LiveModel extends Tag("LiveModel")

@DoNotDiscover
class LLMIntegrationSpec extends AnyFlatSpec with Matchers {

  // Run only where an Ollama server answers
  private def ollamaAvailable: Boolean =
    Try {
      val connection = URI.create("http://localhost:11434").toURL.openConnection()
      connection.setConnectTimeout(1000)
      connection.connect()
    }.isSuccess

  private def client = for {
    config   <- Llm4sConfig.defaultProvider()
    registry <- Llm4sConfig.modelRegistryService()
    given ModelRegistryService = registry
    client <- LLMConnect.getClient(config)
  } yield client

  "LLMClient" should "complete a basic request" taggedAs LiveModel in {
    assume(ollamaAvailable, "Ollama server not available")

    val reply = client.flatMap(_.complete(Conversation(Seq(UserMessage("Say 'hello' and nothing else")))))

    reply.map(_.content.toLowerCase.contains("hello")) shouldBe Right(true)
  }

  it should "stream a reply to its end" taggedAs LiveModel in {
    assume(ollamaAvailable, "Ollama server not available")

    val chunks = ArrayBuffer.empty[StreamedChunk]
    val reply  = client.flatMap(_.streamComplete(Conversation(Seq(UserMessage("Count: 1, 2, 3"))))(chunks += _))

    reply.isRight shouldBe true
    chunks should not be empty
    chunks.last.finishReason should not be empty
  }
}
