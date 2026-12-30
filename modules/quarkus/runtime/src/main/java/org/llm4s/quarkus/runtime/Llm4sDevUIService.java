package org.llm4s.quarkus.runtime;

import io.smallrye.common.annotation.Identifier;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.util.List;
import java.util.Map;
import org.llm4s.javaapi.FrameworkConfig;
import org.llm4s.javaapi.JLlmClient;
import org.llm4s.javaapi.LlmResult;

/** JSON-RPC actions installed by Quarkus Dev UI in local dev mode. */
public class Llm4sDevUIService {

    @Inject
    @Any
    Instance<JLlmClient> clients;

    public List<Provider> providers() {
        Map<String, String> properties = Llm4sProperties.current();
        String defaultSection = FrameworkConfig.defaultSection(properties).orElse(null);
        return FrameworkConfig.sections(properties).stream().map(section -> {
            String prefix = "llm4s.providers." + section;
            return new Provider(section, properties.get(prefix + ".provider"), properties.get(prefix + ".model"),
                section.equals(defaultSection));
        }).toList();
    }

    public PromptResult tryPrompt(String section, String prompt) {
        if (prompt == null || prompt.isBlank()) {
            return new PromptResult(null, "Enter a prompt.");
        }
        if (!FrameworkConfig.sections(Llm4sProperties.current()).contains(section)) {
            return new PromptResult(null, "Choose a configured chat provider.");
        }
        Instance<JLlmClient> selected = clients.select(Identifier.Literal.of(section));
        if (!selected.isResolvable()) {
            return new PromptResult(null, "The selected chat client is unavailable.");
        }
        LlmResult<String> result = selected.get().complete(prompt);
        if (result.isFailure()) {
            // Provider errors can include request details. Keep them out of the Dev UI response.
            return new PromptResult(null, "The provider could not complete the prompt. Check the application logs.");
        }
        return new PromptResult(result.get(), null);
    }

    public record Provider(String section, String provider, String model, boolean defaultProvider) {
    }

    public record PromptResult(String response, String error) {
    }
}
