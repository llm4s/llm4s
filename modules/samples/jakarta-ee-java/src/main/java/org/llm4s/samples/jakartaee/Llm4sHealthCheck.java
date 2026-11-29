package org.llm4s.samples.jakartaee;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.health.HealthCheck;
import org.eclipse.microprofile.health.HealthCheckResponse;
import org.eclipse.microprofile.health.Readiness;

/**
 * The provider and model the client calls, at {@code /health/ready}. The client is built as the application starts
 * (see {@link LlmClientProducer}), so a running application has one. The check does not call the model, so a probe
 * costs no tokens and does not fail when the provider is slow.
 */
@Readiness
@ApplicationScoped
public class Llm4sHealthCheck implements HealthCheck {

    @Inject
    Llm4sSettings settings;

    @Override
    public HealthCheckResponse call() {
        return HealthCheckResponse.named("llm4s")
            .up()
            .withData("provider", settings.provider())
            .withData("model", settings.model())
            .build();
    }
}
