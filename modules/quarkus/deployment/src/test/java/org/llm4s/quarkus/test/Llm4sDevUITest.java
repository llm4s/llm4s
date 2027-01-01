package org.llm4s.quarkus.test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import io.quarkus.devui.tests.DevUIJsonRPCTest;
import io.quarkus.test.QuarkusDevModeTest;
import java.util.Map;
import java.util.logging.Level;
import org.jboss.logmanager.ExtLogRecord;
import org.jboss.shrinkwrap.api.asset.StringAsset;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

public class Llm4sDevUITest extends DevUIJsonRPCTest {

    private static final String CHAT_CONFIG = """
        quarkus.http.port=0
        llm4s.default-provider=main
        llm4s.providers.main.provider=ollama
        llm4s.providers.main.model=main-model
        llm4s.providers.main.base-url=%s/missing
        llm4s.providers."other.team".provider=ollama
        llm4s.providers."other.team".model=other-model
        llm4s.providers."other.team".base-url=%s
        llm4s.providers."other.team".headers.X-Private-Token=fixture-secret
        """;

    @RegisterExtension
    static final QuarkusDevModeTest app = new QuarkusDevModeTest()
        .setLogRecordPredicate(record ->
            "org.llm4s.quarkus.runtime.Llm4sDevUIService".equals(record.getLoggerName()))
        .withApplicationRoot(jar -> {
            String url = System.getProperty(OllamaStub.URL_PROPERTY);
            jar.addAsResource(new StringAsset(CHAT_CONFIG.formatted(url, url)), "application.properties");
        });

    Llm4sDevUITest() {
        super("quarkus-llm4s");
    }

    @BeforeAll
    static void startStub() {
        OllamaStub.start(false);
    }

    @AfterAll
    static void stopStub() {
        OllamaStub.stop();
    }

    @Test
    void listsConfiguredChatProvidersAndTheirDefault() throws Exception {
        given().when().get("/q/dev-ui/quarkus-llm4s/qwc-llm4s-try-prompt.js").then()
            .statusCode(200)
            .body(containsString("customElements.define('qwc-llm4s-try-prompt'"));
        var providers = executeJsonRPCMethod("providers");
        assertEquals(2, providers.size());
        assertEquals("main", providers.get(0).get("section").asText());
        assertEquals("ollama", providers.get(0).get("provider").asText());
        assertEquals("main-model", providers.get(0).get("model").asText());
        assertTrue(providers.get(0).get("defaultProvider").asBoolean());
        assertEquals("other.team", providers.get(1).get("section").asText());
        assertEquals("ollama", providers.get(1).get("provider").asText());
        assertEquals("other-model", providers.get(1).get("model").asText());
        assertFalse(providers.get(1).get("defaultProvider").asBoolean());
        assertEquals(4, providers.get(1).size());
    }

    @Test
    void sendsThePromptThroughTheSelectedClient() throws Exception {
        assertEquals(OllamaStub.REPLY, prompt("other.team", "Hi").get("response").asText());
        assertEquals("The provider could not complete the prompt (SERVICE). Check the application logs.",
            prompt("main", "Hi").get("error").asText());
        assertTrue(app.getLogRecords().stream()
            .filter(record -> record.getLevel().intValue() == Level.WARNING.intValue())
            .map(record -> ExtLogRecord.wrap(record).getFormattedMessage())
            .anyMatch(message -> message.contains("provider section 'main'") && message.contains("HTTP 404")));
    }

    @Test
    void rejectsBlankPromptsAndUnconfiguredSections() throws Exception {
        assertEquals("Enter a prompt.", prompt("other.team", "  ").get("error").asText());
        assertEquals("Choose a configured chat provider.", prompt("unknown", "Hi").get("error").asText());
    }

    private JsonNode prompt(String section, String prompt) throws Exception {
        return executeJsonRPCMethod("tryPrompt", Map.of("section", section, "prompt", prompt));
    }
}
