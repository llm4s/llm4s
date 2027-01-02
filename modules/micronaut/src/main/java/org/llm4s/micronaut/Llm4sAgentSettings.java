package org.llm4s.micronaut;

import io.micronaut.context.annotation.ConfigurationProperties;
import io.micronaut.context.exceptions.ConfigurationException;
import io.micronaut.core.annotation.Nullable;
import io.micronaut.core.bind.annotation.Bindable;
import java.time.Duration;

/**
 * {@code llm4s.agent.*}, in the Spring Boot starter's spelling.
 *
 * @param id the agent's id, as its runs and traces name it
 * @param systemPrompt sent first on every model call; none when unset
 * @param streaming whether the agent's model calls stream
 * @param maxSteps the most model calls and tool rounds of one turn
 * @param timeout the longest one turn may take; the agent's own default when unset
 * @param maxTokens the most tokens one turn may use; the agent's own default when unset
 */
@ConfigurationProperties("llm4s.agent")
record Llm4sAgentSettings(
    @Bindable(defaultValue = "assistant") String id,
    @Nullable String systemPrompt,
    @Bindable(defaultValue = "false") boolean streaming,
    @Bindable(defaultValue = "50") int maxSteps,
    @Nullable Duration timeout,
    @Nullable Long maxTokens) {

    /** Fails, naming the property, when a value is out of range. */
    void check() {
        atLeastOne("max-steps", maxSteps);
        if (maxTokens != null) {
            atLeastOne("max-tokens", maxTokens);
        }
        if (timeout != null && (timeout.isZero() || timeout.isNegative())) {
            throw new ConfigurationException("llm4s.agent.timeout must be positive, was " + timeout);
        }
    }

    private static void atLeastOne(String name, long value) {
        if (value < 1) {
            throw new ConfigurationException("llm4s.agent." + name + " must be at least 1, was " + value);
        }
    }
}
