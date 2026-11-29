package org.llm4s.samples.jakartaee;

import org.eclipse.microprofile.config.Config;
import org.llm4s.javaapi.JLlmClient;
import org.llm4s.javaapi.Llm4s;
import org.llm4s.javaapi.LlmResult;

/**
 * The {@code llm4s.*} keys of MicroProfile Config, and the client they describe. The defaults are in
 * {@code META-INF/microprofile-config.properties}; a system property or an environment variable overrides each key
 * ({@code llm4s.base-url} is {@code LLM4S_BASE_URL}).
 *
 * @param provider which client to build: {@code ollama} or {@code openai-compatible}
 * @param model    the model name, as the provider spells it
 * @param baseUrl  {@code llm4s.base-url}: the provider's endpoint, or null; required by {@code openai-compatible}
 * @param apiKey   {@code llm4s.api-key}, or null; unused by {@code ollama}
 */
public record Llm4sSettings(String provider, String model, String baseUrl, String apiKey) {

    static Llm4sSettings from(Config config) {
        return new Llm4sSettings(
            config.getOptionalValue("llm4s.provider", String.class).orElse("ollama"),
            config.getValue("llm4s.model", String.class),
            config.getOptionalValue("llm4s.base-url", String.class).orElse(null),
            config.getOptionalValue("llm4s.api-key", String.class).orElse(null));
    }

    /** The client, built with the Java facade's builders: a failed result for a missing base URL. */
    LlmResult<JLlmClient> build() {
        return switch (provider) {
            case "ollama" -> {
                var builder = Llm4s.ollama().model(model);
                yield (baseUrl == null ? builder : builder.baseUrl(baseUrl)).build();
            }
            case "openai-compatible" -> {
                var builder = Llm4s.openAiCompatible().model(model).baseUrl(baseUrl);
                yield (apiKey == null ? builder : builder.apiKey(apiKey)).build();
            }
            default -> throw new IllegalStateException(
                "Unknown llm4s.provider '" + provider + "': use ollama or openai-compatible");
        };
    }
}
