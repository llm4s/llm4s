package org.llm4s.quarkus.test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;

import io.quarkus.test.QuarkusExtensionTest;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.llm4s.javaapi.JLlmClient;

/** Exercises Quarkus startup and a real CPU-only Ollama container without any provider properties. */
@EnabledIfSystemProperty(named = "llm4s.test.ollama-dev-services", matches = "true")
class OllamaDevServicesTest {

    @RegisterExtension
    static final QuarkusExtensionTest app = new QuarkusExtensionTest()
        .overrideConfigKey("quarkus.http.test-port", "0");

    @Inject
    JLlmClient client;

    @Inject
    @Named("ollama-dev")
    JLlmClient named;

    @Test
    void theDefaultClientCompletesAgainstTheManagedService() {
        assertSame(client, named);
        assertFalse(client.complete("Say hello in one word.").get().isBlank());
        given().when().get("/q/health/ready").then()
            .statusCode(200)
            .body("checks[0].name", equalTo("llm4s"))
            .body("checks[0].data.section", equalTo("ollama-dev"))
            .body("checks[0].data.provider", equalTo("ollama"));
    }
}
