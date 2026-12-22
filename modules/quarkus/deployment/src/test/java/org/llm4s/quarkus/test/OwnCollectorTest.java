package org.llm4s.quarkus.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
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
 * The application's own {@code MetricsCollector} beans replace the extension's, and the client reports to each of
 * them: here two, each over a registry of its own, while Quarkus's registry gets nothing from llm4s.
 */
class OwnCollectorTest {

    static final SimpleMeterRegistry FIRST = new SimpleMeterRegistry();

    static final SimpleMeterRegistry SECOND = new SimpleMeterRegistry();

    @RegisterExtension
    static final QuarkusExtensionTest app = new QuarkusExtensionTest()
        .withApplicationRoot(jar -> jar.addClasses(OllamaStub.class, Collectors.class))
        .setBeforeAllCustomizer(() -> OllamaStub.start(false))
        .setAfterAllCustomizer(OllamaStub::stop)
        .overrideConfigKey("llm4s.providers.main.provider", "ollama")
        .overrideConfigKey("llm4s.providers.main.model", "stub-model")
        .overrideConfigKey("llm4s.providers.main.base-url", OllamaStub.URL);

    @Inject
    JLlmClient client;

    @Inject
    MeterRegistry quarkusRegistry;

    @Test
    void eachOfTheApplicationsCollectorsRecordsTheCall() {
        assertEquals(OllamaStub.REPLY, client.complete("Hi").get());

        for (SimpleMeterRegistry own : new SimpleMeterRegistry[] {FIRST, SECOND}) {
            assertEquals(1.0, own.get("llm4s.requests").tags("provider", "ollama").counter().count());
        }
        assertNull(quarkusRegistry.find("llm4s.requests").counter());
    }

    @Singleton
    static class Collectors {

        @Produces
        @Singleton
        MetricsCollector first() {
            return new MicrometerMetrics(FIRST);
        }

        @Produces
        @Singleton
        MetricsCollector second() {
            return new MicrometerMetrics(SECOND);
        }
    }
}
