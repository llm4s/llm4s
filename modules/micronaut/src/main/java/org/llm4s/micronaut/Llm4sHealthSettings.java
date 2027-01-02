package org.llm4s.micronaut;

import io.micronaut.context.annotation.ConfigurationProperties;
import io.micronaut.core.bind.annotation.Bindable;
import java.time.Duration;

/**
 * {@code llm4s.health.*}, in the Spring Boot starter's spelling.
 *
 * @param probe whether the check sends the default client a one-token completion
 * @param probeTimeout how long the probe waits for the provider
 * @param probeTtl how long a probe's outcome is reused
 */
@ConfigurationProperties("llm4s.health")
record Llm4sHealthSettings(
    @Bindable(defaultValue = "false") boolean probe,
    @Bindable(defaultValue = "10s") Duration probeTimeout,
    @Bindable(defaultValue = "60s") Duration probeTtl) {
}
