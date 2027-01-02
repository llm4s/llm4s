package org.llm4s.testcontainers;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.llm4s.javaapi.JLlmClient;
import org.llm4s.javaapi.Llm4s;
import org.llm4s.javaapi.LlmResult;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * JUnit 5 example matching `docs/guide/testing-with-the-testkit.md`: starts Ollama via
 * {@link OllamaLlm4sContainer} and runs a completion with no hand-written provider config.
 */
@Testcontainers(disabledWithoutDocker = true)
class OllamaJUnit5Example {

  @Container
  static final OllamaLlm4sContainer OLLAMA =
      OllamaLlm4sContainer.defaultContainer().withChatModel("qwen2.5:0.5b");

  @Test
  void completesPromptWithNoHandWrittenConfig() {
    try (JLlmClient client = Llm4s.createClient(OLLAMA.providerConfig()).get()) {
      LlmResult<String> result = client.complete("Say hi in one word");
      assertTrue(result.isSuccess());
      assertFalse(result.get().trim().isEmpty());
    }
  }
}
