package org.llm4s.micronaut;

import io.micronaut.context.annotation.Factory;
import io.micronaut.context.annotation.Replaces;
import io.micronaut.context.annotation.Requires;
import jakarta.inject.Singleton;
import org.llm4s.javaapi.FakeLlmClient;
import org.llm4s.javaapi.JLlmClient;

/** An application's own client in place of the module's, in the specs that set {@code spec.replaced-client}. */
@Factory
@Requires(property = "spec.replaced-client")
class ReplacedClient {

    @Singleton
    @Replaces(JLlmClient.class)
    JLlmClient client() {
        return FakeLlmClient.replying("The application's own").client();
    }
}
