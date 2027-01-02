package org.llm4s.testcontainers

import org.llm4s.it.tags.Docker
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.atomic.AtomicInteger
import scala.util.Using

/**
 * Verifies that [[OllamaLlm4sContainer]] reuses models cached in the shared `llm4s-ollama-models` Docker volume across
 * container runs instead of calling `ollama pull` again on a second start.
 */
@Docker
class OllamaModelCacheReuseSpec extends AnyFlatSpec with Matchers {

  "OllamaLlm4sContainer" should "reuse a cached model on a second start without pulling it again" in {
    ContainerTestGate.requireDocker()

    val model  = Llm4sContainerDefaults.OllamaDefaultChatModel
    val volume = Llm4sContainerDefaults.OllamaModelCacheVolume

    Using.resource(
      OllamaLlm4sContainer().withChatModel(model).withModelCacheVolume(volume)
    ) { first =>
      first.start()
      first.ollamaConfig.model shouldBe ModelName(model)
    }

    val pullCalls = new AtomicInteger(0)
    val second = new OllamaLlm4sContainer() {
      override def pullModel(m: String): Result[Unit] = {
        pullCalls.incrementAndGet()
        super.pullModel(m)
      }
    }
    second.withChatModel(model).withModelCacheVolume(volume)

    Using.resource(second) { ollama =>
      ollama.start()
      ollama.isRunning shouldBe true
      ollama.ollamaConfig.model shouldBe ModelName(model)
      pullCalls.get shouldBe 0
    }
  }
}
