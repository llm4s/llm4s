package org.llm4s.quarkus.test;

import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.QuarkusExtensionTest;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.llm4s.javaapi.JLlmClient;

class OllamaDevServicesDisabledTest {

    @RegisterExtension
    static final QuarkusExtensionTest app = new QuarkusExtensionTest()
        .overrideConfigKey("quarkus.http.test-port", "0")
        .overrideConfigKey("llm4s.ollama.devservices.enabled", "false");

    @Inject
    Instance<JLlmClient> clients;

    @Test
    void noFallbackClientIsRegistered() {
        assertTrue(clients.isUnsatisfied());
    }
}
