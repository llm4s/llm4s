package org.llm4s.micronaut;

import io.micronaut.context.annotation.EachBean;
import io.micronaut.context.annotation.Factory;
import io.micronaut.context.annotation.Primary;
import io.micronaut.context.annotation.Requires;
import io.micronaut.context.exceptions.ConfigurationException;
import io.micronaut.core.annotation.Nullable;
import jakarta.inject.Singleton;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.llm4s.agent.graph.Checkpointer;
import org.llm4s.javaapi.FrameworkConfig;
import org.llm4s.javaapi.JAgent;
import org.llm4s.javaapi.JAgentBuilder;
import org.llm4s.javaapi.JEmbeddingClient;
import org.llm4s.javaapi.JLlmClient;
import org.llm4s.javaapi.JTool;
import org.llm4s.javaapi.Llm4s;
import org.llm4s.javaapi.LlmResult;
import org.llm4s.trace.Tracing;

/** The beans an application injects; {@code @Replaces} puts its own in the place of any of them. */
@Factory
@Requires(property = "llm4s.enabled", notEquals = "false")
class Llm4sFactory {

    /** The client of the default section. */
    @Singleton
    @Primary
    JLlmClient client(Llm4sClients clients) {
        return clients.defaultClient();
    }

    /** The client of each section, {@code @Named} after it. */
    @EachBean(Llm4sSection.class)
    JLlmClient sectionClient(Llm4sSection section, Llm4sClients clients) {
        return clients.section(section.name());
    }

    /** The client of the embedding model {@code llm4s.embeddings.model} names. */
    @Singleton
    @Requires(property = "llm4s.embeddings.model")
    JEmbeddingClient embeddingClient(Llm4sProperties properties) {
        Map<String, String> configured = properties.forEmbeddings();
        String model = FrameworkConfig.embeddingModel(configured)
            .orElseThrow(() -> new ConfigurationException("llm4s.embeddings.model is blank"));
        return built(FrameworkConfig.embeddingClient(configured, model),
            "embedding client of llm4s.embeddings.model=" + model);
    }

    /** An agent on the default client, with the application's tools, checkpointer and tracer. */
    @Singleton
    @Requires(property = "llm4s.agent.enabled", value = "true")
    JAgent agent(JLlmClient client, Llm4sAgentSettings settings, Collection<JTool> tools,
                 @Nullable Checkpointer checkpointer, @Nullable Tracing tracing) {
        settings.check();
        JAgentBuilder builder = Llm4s.agentBuilder(settings.id(), client)
            .tools(List.copyOf(tools))
            .streaming(settings.streaming())
            .maxSteps(settings.maxSteps());
        if (settings.systemPrompt() != null) {
            builder = builder.systemPrompt(settings.systemPrompt());
        }
        if (checkpointer != null) {
            builder = builder.checkpointer(checkpointer);
        }
        if (tracing != null) {
            builder = builder.tracing(tracing);
        }
        JAgent agent = built(builder.build(), "agent of llm4s.agent");
        if (settings.timeout() != null) {
            agent = agent.withTimeout(settings.timeout());
        }
        return settings.maxTokens() == null ? agent : agent.withMaxTokens(settings.maxTokens());
    }

    private static <T> T built(LlmResult<T> result, String what) {
        if (result.isFailure()) {
            throw new ConfigurationException(
                "Cannot build the " + what + ": " + result.getError().getMessage(), result.getError());
        }
        return result.get();
    }
}
