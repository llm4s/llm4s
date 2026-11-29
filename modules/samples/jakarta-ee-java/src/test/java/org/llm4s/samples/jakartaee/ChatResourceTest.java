package org.llm4s.samples.jakartaee;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.llm4s.javaapi.FakeLlmClient;
import org.llm4s.javaapi.LlmErrorKind;

/**
 * The resource's replies, with a FakeLlmClient: no server, no model, no key. Building a JAX-RS {@code Response} needs
 * the server's Jakarta REST implementation, so ChatIT checks those on Open Liberty.
 */
class ChatResourceTest {

    @Test
    void answersAndMapsAFailureToItsStatus() {
        FakeLlmClient fake = FakeLlmClient.builder()
            .reply("Jakarta EE is a set of Java specifications.")
            .failWith(LlmErrorKind.TIMEOUT, "too slow")
            .failWith(LlmErrorKind.RATE_LIMIT, "slow down")
            .build();
        ChatResource resource = new ChatResource(fake.client());

        assertEquals(new ChatResource.Reply(200, "Jakarta EE is a set of Java specifications."),
            resource.answer("What is Jakarta EE?"));
        assertEquals(List.of("What is Jakarta EE?"), fake.prompts());

        assertEquals(new ChatResource.Reply(504, "TIMEOUT: too slow"), resource.answer("Again"));
        assertEquals(429, resource.answer("And again").status());
    }

    @Test
    void rejectsAnEmptyQuestionWithoutCallingTheModel() {
        FakeLlmClient fake = FakeLlmClient.replying("unused");
        ChatResource resource = new ChatResource(fake.client());

        assertEquals(400, resource.answer(" ").status());
        assertEquals(400, resource.answer(null).status());
        assertEquals(0, fake.callCount());
    }
}
