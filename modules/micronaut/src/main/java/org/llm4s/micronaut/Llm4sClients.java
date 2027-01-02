package org.llm4s.micronaut;

import io.micronaut.context.exceptions.ConfigurationException;
import io.micronaut.core.annotation.Nullable;
import jakarta.annotation.PreDestroy;
import jakarta.inject.Singleton;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.llm4s.javaapi.FakeLlmClient;
import org.llm4s.javaapi.FrameworkConfig;
import org.llm4s.javaapi.JLlmClient;
import org.llm4s.javaapi.LlmResult;
import org.llm4s.metrics.MetricsCollector;
import scala.jdk.javaapi.CollectionConverters;

/** The clients of the sections, each built when it is first asked for, kept, and closed with the context. */
@Singleton
class Llm4sClients {

    private final Llm4sProperties properties;
    private final List<MetricsCollector> collectors;
    private final FakeLlmClient fake;
    private final Map<String, JLlmClient> built = new ConcurrentHashMap<>();

    Llm4sClients(Llm4sProperties properties, Collection<MetricsCollector> collectors, @Nullable FakeLlmClient fake) {
        this.properties = properties;
        this.collectors = List.copyOf(collectors);
        this.fake = fake;
    }

    JLlmClient defaultClient() {
        if (fake != null) {
            return fake.client();
        }
        return section(properties.defaultSection().orElseThrow(() -> new ConfigurationException(
            properties.sections().isEmpty()
                ? "No llm4s client is configured: set llm4s.providers.<name>.provider and llm4s.providers.<name>.model"
                : "llm4s.default-provider is not set: name one of the sections of llm4s.providers ("
                    + String.join(", ", properties.sections()) + ")")));
    }

    JLlmClient section(String section) {
        return fake != null ? fake.client() : built.computeIfAbsent(section, this::build);
    }

    @PreDestroy
    void close() {
        built.values().forEach(JLlmClient::close);
    }

    private JLlmClient build(String section) {
        LlmResult<JLlmClient> client = FrameworkConfig.client(properties.forSection(section), section, collector());
        if (client.isFailure()) {
            throw new ConfigurationException("Cannot build the llm4s client of llm4s.providers." + section + ": "
                + client.getError().getMessage(), client.getError());
        }
        return client.get();
    }

    /** The collectors as one; null, which records nothing, for none. */
    private MetricsCollector collector() {
        return switch (collectors.size()) {
            case 0 -> null;
            case 1 -> collectors.get(0);
            default -> MetricsCollector.compose(CollectionConverters.asScala(collectors).toList());
        };
    }
}
