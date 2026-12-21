package org.llm4s.quarkus.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.quarkus.arc.Arc;
import io.quarkus.test.QuarkusExtensionTest;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.llm4s.javaapi.JLlmClient;
import org.llm4s.metrics.MetricsCollector;
import org.llm4s.metrics.MicrometerMetrics;

/**
 * With quarkus-micrometer and llm4s-observability-micrometer, the client's calls are recorded in Quarkus's
 * {@code MeterRegistry}: the request, its duration and the tokens the stub reports, under llm4s's meter names.
 */
class MetricsTest {

    @RegisterExtension
    static final QuarkusExtensionTest app = new QuarkusExtensionTest()
        .withApplicationRoot(jar -> jar.addClasses(OllamaStub.class, Registry.class))
        .setBeforeAllCustomizer(() -> OllamaStub.start(false))
        .setAfterAllCustomizer(OllamaStub::stop)
        .overrideConfigKey("llm4s.providers.main.provider", "ollama")
        .overrideConfigKey("llm4s.providers.main.model", "stub-model")
        .overrideConfigKey("llm4s.providers.main.base-url", OllamaStub.URL);

    @Inject
    JLlmClient client;

    @Inject
    MeterRegistry registry;

    @Test
    void theClientsCallsAreRecordedInQuarkussRegistry() {
        assertEquals(OllamaStub.REPLY, client.complete("Hi").get());

        assertEquals(1.0, registry.get("llm4s.requests")
            .tags("provider", "ollama", "model", "stub-model", "status", "success").counter().count());
        assertEquals(1L, registry.get("llm4s.request.duration").tags("provider", "ollama").timer().count());
        assertEquals(12.0, registry.get("llm4s.tokens").tags("type", "input").counter().count());
        assertEquals(5.0, registry.get("llm4s.tokens").tags("type", "output").counter().count());
    }

    @Test
    void theCollectorIsTheExtensionsMicrometerOne() {
        var collector = Arc.container().select(MetricsCollector.class).get();
        assertNotNull(collector);
        assertInstanceOf(MicrometerMetrics.class, collector);
    }

    /** A registry the meters land in: Quarkus adds an application's MeterRegistry beans to its composite. */
    @Singleton
    static class Registry {

        @Produces
        @Singleton
        SimpleMeterRegistry simple() {
            return new SimpleMeterRegistry();
        }
    }
}
