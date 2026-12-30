package org.llm4s.javaapi.usage;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import org.llm4s.javaapi.JCircuitBreaker;
import org.llm4s.javaapi.JLlmClient;
import org.llm4s.javaapi.JRetry;
import org.llm4s.javaapi.LlmResult;
import org.llm4s.javaapi.Llm4s;

/**
 * The client builders' retries, circuit breaker and deadline as a Java application in its own package sets them
 * (#4502). Driven by {@code ClientReliabilitySpec}, which points each one at a local server standing in for the provider.
 */
public final class ClientReliabilityCheck {
  private ClientReliabilityCheck() {}

  /** Every builder's client at {@code baseUrl}, with the same three settings, by the builder's name on {@code Llm4s}. */
  public static Map<String, LlmResult<JLlmClient>> each(
      String baseUrl, JRetry retry, JCircuitBreaker circuitBreaker, Duration deadline) {
    Map<String, LlmResult<JLlmClient>> clients = new LinkedHashMap<>();
    clients.put("openAi", Llm4s.openAi().apiKey("k").model("gpt-4o-mini").baseUrl(baseUrl + "/v1")
        .retry(retry).circuitBreaker(circuitBreaker).deadline(deadline).build());
    clients.put("anthropic", Llm4s.anthropic().apiKey("k").model("claude-sonnet-4-20250514").baseUrl(baseUrl)
        .retry(retry).circuitBreaker(circuitBreaker).deadline(deadline).build());
    clients.put("gemini", Llm4s.gemini().apiKey("k").model("gemini-2.0-flash").baseUrl(baseUrl)
        .retry(retry).circuitBreaker(circuitBreaker).deadline(deadline).build());
    clients.put("ollama", Llm4s.ollama().model("llama3.2").baseUrl(baseUrl)
        .retry(retry).circuitBreaker(circuitBreaker).deadline(deadline).build());
    clients.put("openAiCompatible", Llm4s.openAiCompatible().model("local-model").baseUrl(baseUrl + "/v1")
        .retry(retry).circuitBreaker(circuitBreaker).deadline(deadline).build());
    clients.put("azureOpenAi", Llm4s.azureOpenAi().endpoint(baseUrl).apiKey("k").model("my-deployment")
        .retry(retry).circuitBreaker(circuitBreaker).deadline(deadline).build());
    return clients;
  }
}
