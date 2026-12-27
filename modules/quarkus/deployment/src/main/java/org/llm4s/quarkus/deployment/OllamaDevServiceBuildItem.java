package org.llm4s.quarkus.deployment;

import io.quarkus.builder.item.SimpleBuildItem;
import java.util.Map;

/** The provider properties shared by build-time client planning and the Ollama Dev Service. */
final class OllamaDevServiceBuildItem extends SimpleBuildItem {

    static final String PREFIX = "llm4s.providers.ollama-dev.";

    private final Map<String, String> providerProperties;

    OllamaDevServiceBuildItem(String model) {
        this.providerProperties = Map.of(PREFIX + "provider", "ollama", PREFIX + "model", model);
    }

    Map<String, String> providerProperties() {
        return providerProperties;
    }
}
