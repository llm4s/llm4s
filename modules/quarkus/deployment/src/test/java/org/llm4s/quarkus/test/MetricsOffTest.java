package org.llm4s.quarkus.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import io.quarkus.arc.Arc;
import io.quarkus.test.QuarkusExtensionTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.llm4s.javaapi.JLlmClient;
import org.llm4s.metrics.MetricsCollector;

/**
 * With {@code quarkus.micrometer.enabled=false} the Micrometer extension is on the classpath but has no
 * {@code MeterRegistry}: the extension registers no collector, and the client still answers.
 */
class MetricsOffTest {

    @RegisterExtension
    static final QuarkusExtensionTest app = new QuarkusExtensionTest()
        .withApplicationRoot(jar -> jar.addClass(OllamaStub.class))
        .setBeforeAllCustomizer(() -> OllamaStub.start(false))
        .setAfterAllCustomizer(OllamaStub::stop)
        .overrideConfigKey("quarkus.micrometer.enabled", "false")
        .overrideConfigKey("llm4s.providers.main.provider", "ollama")
        .overrideConfigKey("llm4s.providers.main.model", "stub-model")
        .overrideConfigKey("llm4s.providers.main.base-url", OllamaStub.URL);

    @Inject
    JLlmClient client;

    @Test
    void noCollectorIsRegisteredAndTheClientAnswers() {
        assertFalse(Arc.container().select(MetricsCollector.class).isResolvable());
        assertEquals(OllamaStub.REPLY, client.complete("Hi").get());
    }
}
