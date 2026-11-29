package org.llm4s.samples.jakartaee;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.llm4s.javaapi.JLlmClient;
import org.llm4s.javaapi.LlmErrorKind;
import org.llm4s.javaapi.LlmResult;

/** Choosing the builder, without a server. ChatIT checks that MicroProfile Config reaches it on Open Liberty. */
class Llm4sSettingsTest {

    @Test
    void buildsEachProvider() {
        for (Llm4sSettings s : new Llm4sSettings[] {
            new Llm4sSettings("ollama", "m", null, null),
            new Llm4sSettings("ollama", "m", "http://127.0.0.1:1", null),
            new Llm4sSettings("openai-compatible", "m", "http://127.0.0.1:1/v1", "sk-test"),
        }) {
            LlmResult<JLlmClient> client = s.build();
            assertTrue(client.isSuccess(), () -> s.provider() + ": " + client.getError().getMessage());
            client.get().close();
        }
    }

    @Test
    void reportsAMissingBaseUrlAndRefusesAnUnknownProvider() {
        LlmResult<JLlmClient> client = new Llm4sSettings("openai-compatible", "m", null, null).build();
        assertEquals(LlmErrorKind.VALIDATION, client.getError().getKind());
        assertThrows(IllegalStateException.class, () -> new Llm4sSettings("nope", "m", null, null).build());
    }
}
