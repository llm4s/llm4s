package org.llm4s.samples.micronaut;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.client.HttpClient;
import io.micronaut.http.client.annotation.Client;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import io.micronaut.test.support.TestPropertyProvider;
import jakarta.inject.Inject;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.llm4s.javaapi.JLlmClient;

/** The client {@code application.yml} describes, injected with no factory; only its base URL is the test's stub. */
@MicronautTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ConfiguredClientTest implements TestPropertyProvider {

    private HttpServer ollama;
    private volatile String received = "";

    @Inject
    JLlmClient client;

    @Inject
    @Client("/")
    HttpClient http;

    @Override
    public Map<String, String> getProperties() {
        try {
            ollama = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        ollama.createContext("/api/chat", exchange -> {
            received = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            byte[] reply = "{\"model\":\"m\",\"message\":{\"role\":\"assistant\",\"content\":\"Hello\"},\"done\":true}"
                .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, reply.length);
            exchange.getResponseBody().write(reply);
            exchange.close();
        });
        ollama.start();
        return Map.of("llm4s.providers.main.base-url", "http://127.0.0.1:" + ollama.getAddress().getPort());
    }

    @AfterAll
    void stop() {
        ollama.stop(0);
    }

    @Test
    void callsTheConfiguredModel() {
        assertEquals("Hello", client.complete("Hi").get());
        assertTrue(received.contains("llama3.2"), received);
    }

    @Test
    void reportsTheProviderInTheHealthCheck() {
        for (String path : new String[] {"/health", "/health/readiness"}) {
            String health = http.toBlocking().retrieve(HttpRequest.GET(path));
            assertTrue(health.contains("\"llm4s\""), health);
            assertTrue(health.contains("\"status\":\"UP\""), health);
            assertTrue(health.contains("\"provider\":\"ollama\""), health);
            assertTrue(health.contains("\"model\":\"llama3.2\""), health);
        }
    }
}
