package org.llm4s.spring

import org.springframework.boot.context.properties.ConfigurationProperties

import java.time.Duration
import scala.beans.BeanProperty

/** Sizing of the executor behind [[LLM4STemplate]]'s `completeAsync` (`llm4s.async.*`). */
class AsyncProperties {

  /** Maximum worker threads of the default `llm4sTaskExecutor` (idle threads time out). */
  @BeanProperty var maxThreads: Int = 16

  /** Pending `completeAsync` calls the default executor queues before rejecting new ones. */
  @BeanProperty var queueCapacity: Int = 1000
}

/** Health indicator settings (`llm4s.health.*`). */
class HealthProperties {

  /** Opt in to a real provider call (one token) per probe; off by default because it bills. */
  @BeanProperty var probe: Boolean = false

  /** How long a probe result is reused, so health polling does not hit the provider each time. */
  @BeanProperty var probeTtl: Duration = Duration.ofSeconds(60)

  /** A probe slower than this is cancelled (interrupting the provider call) and reports DOWN. */
  @BeanProperty var probeTimeout: Duration = Duration.ofSeconds(10)
}

/** The auto-configured agent (`llm4s.agent.*`, #2279). */
class AgentProperties {

  /** Whether to register the `llm4sAgent` bean; `false` registers none, the tools bean still. */
  @BeanProperty var enabled: Boolean = true

  /** The agent's id, as its runs and traces name it. */
  @BeanProperty var id: String = "assistant"

  /** The system prompt, sent first on every model call; none when empty. */
  @BeanProperty var systemPrompt: String = ""

  /** Whether the agent's model calls stream, so `JAgent.stream` carries the answer's text deltas. */
  @BeanProperty var streaming: Boolean = false

  /** The most model calls and tool rounds one turn may take before it ends `STEP_LIMIT_REACHED`; at least 1. */
  @BeanProperty var maxSteps: Int = 50

  /** Maximum duration of one agent turn. An unset value keeps the agent's default timeout. */
  @BeanProperty var timeout: Duration = null

  /** Maximum tokens one agent turn may consume. An unset value keeps the agent's default token limit. */
  @BeanProperty var maxTokens: java.lang.Long = null
}

/** When the client sends a failed call again (`llm4s.reliability.retry.*`, #4502). */
class RetryProperties {

  /** The most attempts one call makes, the first included; 1, the default, never sends a call again. */
  @BeanProperty var maxAttempts: Int = 1

  /** The wait before the second attempt, doubled before each one after it; a provider's `Retry-After` replaces it. */
  @BeanProperty var baseDelay: Duration = Duration.ofSeconds(1)

  /** The longest wait between two attempts. */
  @BeanProperty var maxDelay: Duration = Duration.ofSeconds(32)
}

/** When the client stops calling a provider that keeps failing (`llm4s.reliability.circuit-breaker.*`, #4502). */
class CircuitBreakerProperties {

  /** The calls in a row that must fail to open the circuit; 0, the default, is no circuit breaker. */
  @BeanProperty var failureThreshold: Int = 0

  /** How long the open circuit refuses calls before it lets one through. */
  @BeanProperty var recoveryTimeout: Duration = Duration.ofSeconds(30)

  /** The calls let through after that which must succeed to close the circuit. */
  @BeanProperty var successThreshold: Int = 2
}

/** The auto-configured client's retries, circuit breaker and deadline (`llm4s.reliability.*`, #4502): none unless set. */
class ReliabilityProperties {

  @BeanProperty var retry: RetryProperties = new RetryProperties

  @BeanProperty var circuitBreaker: CircuitBreakerProperties = new CircuitBreakerProperties

  /** How long the attempts of one call and the waits between them may take together; no limit when unset. */
  @BeanProperty var deadline: Duration = scala.compiletime.uninitialized
}

@ConfigurationProperties(prefix = "llm4s")
class Llm4sProperties {

  @BeanProperty var enabled: Boolean = true

  @BeanProperty var provider: String = ""

  @BeanProperty var model: String = ""

  @BeanProperty var apiKey: String = ""

  @BeanProperty var baseUrl: String = ""

  @BeanProperty var organization: String = ""

  /** OpenAI only: `responses` or `chat-completions`; blank lets the client choose. */
  @BeanProperty var api: String = ""

  /** OpenAI only: whether a thread keeps the model's reasoning across requests on the Responses API. */
  @BeanProperty var keepReasoning: Boolean = true

  /** OpenAI only: the reasoning summary to ask for, `auto`, `concise` or `detailed`; blank asks for none. */
  @BeanProperty var reasoningSummary: String = ""

  @BeanProperty var contextWindow: Int = 128000

  @BeanProperty var reserveCompletion: Int = 4096

  @BeanProperty var async: AsyncProperties = new AsyncProperties

  @BeanProperty var health: HealthProperties = new HealthProperties

  @BeanProperty var reliability: ReliabilityProperties = new ReliabilityProperties

  @BeanProperty var agent: AgentProperties = new AgentProperties

  @BeanProperty var aiServices: AiServicesProperties = new AiServicesProperties
}

/** The discovery of `@AiService` interfaces (`llm4s.ai-services.*`, #2784). */
class AiServicesProperties {

  /** Whether to build every `@AiService` interface found and register it as a bean. */
  @BeanProperty var enabled: Boolean = true

  /**
   * The packages searched for `@AiService` interfaces, with their subpackages. They replace the application's own
   * packages (its `@SpringBootApplication` class's), which are searched when this is empty, rather than add to them.
   */
  @BeanProperty var basePackages: java.util.List[String] = new java.util.ArrayList[String]()
}
