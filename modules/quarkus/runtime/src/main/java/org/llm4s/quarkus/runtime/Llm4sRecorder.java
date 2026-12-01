package org.llm4s.quarkus.runtime;

import io.quarkus.arc.SyntheticCreationalContext;
import io.quarkus.runtime.annotations.Recorder;
import io.quarkus.runtime.configuration.ConfigurationException;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.util.TypeLiteral;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import org.llm4s.javaapi.FrameworkConfig;
import org.llm4s.javaapi.JEmbeddingClient;
import org.llm4s.javaapi.JLlmClient;
import org.llm4s.javaapi.LlmResult;
import org.llm4s.metrics.MetricsCollector;
import scala.jdk.javaapi.CollectionConverters;

/** Builds the clients the extension's beans hold, from the properties of the running application. */
@Recorder
public class Llm4sRecorder {

    /** The injection point of {@link #client}: every unqualified {@code MetricsCollector} bean, none or several. */
    public static final TypeLiteral<Instance<MetricsCollector>> COLLECTORS = new TypeLiteral<>() {
    };

    /**
     * The client of section {@code section} of {@code llm4s.providers}, reporting its calls to every unqualified
     * {@code MetricsCollector} bean: the extension's Micrometer one, or the application's own.
     */
    public Function<SyntheticCreationalContext<JLlmClient>, JLlmClient> client(String section) {
        return context -> {
            MetricsCollector metrics = collector(context.getInjectedReference(COLLECTORS).stream().toList());
            LlmResult<JLlmClient> client = FrameworkConfig.client(Llm4sProperties.current(), section, metrics);
            if (client.isFailure()) {
                String prefix = "llm4s.providers." + section;
                throw new ConfigurationException(
                    "Cannot build the llm4s client of " + prefix + ": " + client.getError().getMessage(),
                    Set.of(prefix));
            }
            return client.get();
        };
    }

    /** Several collectors as one; null, which records nothing, for none. */
    static MetricsCollector collector(List<MetricsCollector> collectors) {
        return switch (collectors.size()) {
            case 0 -> null;
            case 1 -> collectors.get(0);
            default -> MetricsCollector.compose(CollectionConverters.asScala(collectors).toList());
        };
    }

    /** The client of the embedding model {@code llm4s.embeddings.model} names. */
    public Function<SyntheticCreationalContext<JEmbeddingClient>, JEmbeddingClient> embeddingClient() {
        return context -> {
            var properties = Llm4sProperties.current();
            String model = FrameworkConfig.embeddingModel(properties).orElseThrow(() -> new ConfigurationException(
                "llm4s.embeddings.model is not set", Set.of("llm4s.embeddings.model")));
            LlmResult<JEmbeddingClient> client = FrameworkConfig.embeddingClient(properties, model);
            if (client.isFailure()) {
                throw new ConfigurationException(
                    "Cannot build the llm4s embedding client of llm4s.embeddings.model=" + model + ": "
                        + client.getError().getMessage(),
                    Set.of("llm4s.embeddings.model"));
            }
            return client.get();
        };
    }
}
