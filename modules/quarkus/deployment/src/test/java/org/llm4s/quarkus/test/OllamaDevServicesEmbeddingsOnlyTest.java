package org.llm4s.quarkus.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.QuarkusExtensionTest;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.llm4s.javaapi.JEmbeddingClient;
import org.llm4s.javaapi.JLlmClient;

class OllamaDevServicesEmbeddingsOnlyTest {

    @RegisterExtension
    static final QuarkusExtensionTest app = new QuarkusExtensionTest()
        .withApplicationRoot(jar -> jar.addClass(OllamaStub.class))
        .setBeforeAllCustomizer(() -> OllamaStub.start(false))
        .setAfterAllCustomizer(OllamaStub::stop)
        .overrideConfigKey("quarkus.http.test-port", "0")
        .overrideConfigKey("llm4s.embeddings.model", "ollama/stub-embed")
        .overrideConfigKey("llm4s.embeddings.ollama.base-url", OllamaStub.URL)
        // Fail without pulling an image if the fallback unexpectedly reaches Testcontainers.
        .overrideConfigKey("llm4s.ollama.devservices.image-name", "invalid image name");

    @Inject
    @Any
    Instance<JLlmClient> chats;

    @Inject
    JEmbeddingClient embeddings;

    @Test
    void theEmbeddingClientWorksWithoutTheChatFallback() {
        assertTrue(chats.isUnsatisfied());
        assertEquals("stub-embed", embeddings.model());
        assertEquals(3, embeddings.embed(List.of("a")).get().vectors().get(0).length);
    }
}
