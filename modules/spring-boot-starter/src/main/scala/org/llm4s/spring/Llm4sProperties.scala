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
