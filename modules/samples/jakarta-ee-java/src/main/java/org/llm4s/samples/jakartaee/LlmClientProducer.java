package org.llm4s.samples.jakartaee;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.Startup;
import jakarta.enterprise.inject.Disposes;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.eclipse.microprofile.config.Config;
import org.llm4s.javaapi.JLlmClient;
import org.llm4s.javaapi.LlmResult;

/** Produces the application's one {@link JLlmClient} from MicroProfile Config, and closes it when the application stops. */
@ApplicationScoped
public class LlmClientProducer {

    @Inject
    Config config;

    @Produces
    Llm4sSettings settings() {
        return Llm4sSettings.from(config);
    }

    // JLlmClient is a final class, so CDI cannot proxy it, and a normal scope such as @ApplicationScoped needs a
    // proxy. @Singleton is a pseudo-scope without one: still one client for the whole application.
    @Produces
    @Singleton
    JLlmClient client(Llm4sSettings settings) {
        LlmResult<JLlmClient> client = settings.build();
        if (client.isFailure()) {
            throw new IllegalStateException(
                "Cannot build the llm4s client: " + client.getError().getMessage(), client.getError());
        }
        return client.get();
    }

    // Called when the application stops: closes the client's connections and threads.
    void close(@Disposes JLlmClient client) {
        client.close();
    }

    // Builds the client as the application starts, so a misconfiguration fails the deployment, not the first request.
    void buildAtStartup(@Observes Startup event, JLlmClient client) {
    }
}
