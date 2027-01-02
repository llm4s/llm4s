package org.llm4s.testcontainers

import org.llm4s.it.tags.Docker
import org.llm4s.llmconnect.LLMConnect
import org.llm4s.llmconnect.model.{ Conversation, UserMessage }
import org.llm4s.model.ModelRegistryService
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.util.Using

/**
 * ScalaTest example from `docs/guide/testing-with-the-testkit.md`: starts Ollama via [[OllamaLlm4sContainer]] and runs
 * a completion with no hand-written provider config.
 */
@Docker
class OllamaScalaTestExampleSpec extends AnyFlatSpec with Matchers {

  "OllamaLlm4sContainer" should "start Ollama and complete a prompt with no hand-written config" in {
    ContainerTestGate.requireDocker()

    // guide-block
    Using.resource(OllamaLlm4sContainer().withChatModel("qwen2.5:0.5b")) { ollama =>
      ollama.start()

      val reply = for {
        registry <- ModelRegistryService.default()
        given ModelRegistryService = registry
        client <- LLMConnect.getClient(ollama.providerConfig)
        answer <- Using.resource(client)(_.complete(Conversation(Seq(UserMessage("Say hi in one word")))))
      } yield answer

      reply.map(_.content.trim.nonEmpty) shouldBe Right(true)
    }
    // end-guide-block
  }
}
