package org.llm4s.testcontainers;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.llm4s.javaapi.JLlmClient;
import org.llm4s.javaapi.LlmResult;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.test.annotation.DirtiesContext;

/**
 * End-to-end Spring Boot {@code @ServiceConnection} test with a real {@link OllamaLlm4sContainer}:
 * verifies Spring discovers the annotated container bean, resolves {@code OllamaConnectionDetails}
 * via {@code OllamaContainerConnectionDetailsFactory}, configures {@link JLlmClient} with no
 * hand-written {@code llm4s.*} properties, and completes a prompt.
 */
@SpringBootTest(
    classes = OllamaServiceConnectionTest.Config.class,
    webEnvironment = SpringBootTest.WebEnvironment.NONE)
@DirtiesContext
class OllamaServiceConnectionTest {

  @TestConfiguration(proxyBeanMethods = false)
  @EnableAutoConfiguration
  static class Config {

    @Bean
    @ServiceConnection
    OllamaLlm4sContainer ollamaContainer() {
      return OllamaLlm4sContainer.defaultContainer().withChatModel("qwen2.5:0.5b");
    }
  }

  @Autowired private JLlmClient client;

  @Test
  void serviceConnectionConfiguresClientAndCompletesPrompt() {
    assertNotNull(client, "JLlmClient bean should be auto-configured from @ServiceConnection");
    LlmResult<String> result = client.complete("Say hi in one word");
    assertTrue(
        result.isSuccess(),
        () -> "Expected completion to succeed, got: " + result.getError().getMessage());
    assertFalse(result.get().trim().isEmpty(), "Expected non-empty completion text");
  }
}
