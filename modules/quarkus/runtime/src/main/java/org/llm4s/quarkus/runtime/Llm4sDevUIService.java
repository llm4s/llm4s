package org.llm4s.quarkus.runtime;

import io.smallrye.common.annotation.Identifier;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.util.List;
import java.util.Map;
import org.jboss.logging.Logger;
import org.llm4s.javaapi.FrameworkConfig;
import org.llm4s.javaapi.JLlmClient;
import org.llm4s.javaapi.LlmException;
import org.llm4s.javaapi.LlmResult;
import org.llm4s.util.Redaction;

/** JSON-RPC actions installed by Quarkus Dev UI in local dev mode. */
public class Llm4sDevUIService {

    private static final Logger LOG = Logger.getLogger(Llm4sDevUIService.class);

    @Inject
    @Any
    Instance<JLlmClient> clients;

    public List<Provider> providers() {
        Map<String, String> properties = Llm4sProperties.current();
        String defaultSection = FrameworkConfig.defaultSection(properties).orElse(null);
        return FrameworkConfig.sections(properties).stream().map(section -> new Provider(section,
            FrameworkConfig.providerProperty(properties, section, "provider").orElse(null),
            FrameworkConfig.providerProperty(properties, section, "model").orElse(null),
            section.equals(defaultSection))).toList();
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
            LlmException error = result.getError();
            String message = Redaction.safeBody(error.getMessage(), 2048).replace('\r', ' ').replace('\n', ' ');
            LOG.warnf("Dev UI prompt failed for provider section '%s': %s", section, message);
            return new PromptResult(null, "The provider could not complete the prompt (" + error.getKind()
                + "). Check the application logs.");
        }
        return new PromptResult(result.get(), null);
    }

    public record Provider(String section, String provider, String model, boolean defaultProvider) {
    }

    public record PromptResult(String response, String error) {
    }
}
