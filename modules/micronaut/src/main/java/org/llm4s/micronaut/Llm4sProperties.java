package org.llm4s.micronaut;

import io.micronaut.context.env.Environment;
import io.micronaut.context.env.PropertyPlaceholderResolver;
import io.micronaut.context.env.PropertySource;
import io.micronaut.core.order.OrderUtil;
import jakarta.inject.Singleton;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.llm4s.javaapi.FrameworkConfig;

/**
 * The application's {@code llm4s.*} properties, read from Micronaut's property sources.
 *
 * <p>The sources are read one by one rather than through {@link Environment#getProperties(String)}, which offers an
 * environment variable under every key it could stand for: {@code LLM4S_PROVIDERS_MAIN_API_KEY} would add sections
 * {@code main-api} and {@code main-api-key} next to {@code main}. Here a variable is one key, of the longest section
 * name it matches. Of two sources with the same key, however each spells it, Micronaut's later one wins.
 */
@Singleton
class Llm4sProperties {

    private static final String PROVIDERS = "llm4s.providers.";

    /** {@code LLM4S_PROVIDERS_MAIN_API_KEY}: the block, and the section's name and the key still in one. */
    private static final Pattern IN_BLOCK = Pattern.compile("LLM4S_(PROVIDERS|CREDENTIALS|EMBEDDINGS)_(\\w+?_\\w+)");

    private final Map<String, String> unexpanded;
    private final PropertyPlaceholderResolver placeholders;

    Llm4sProperties(Environment environment) {
        this.placeholders = environment.getPlaceholderResolver();
        this.unexpanded = read(environment);
    }

    /** The sections of {@code llm4s.providers}, in alphabetical order. */
    List<String> sections() {
        return FrameworkConfig.sections(unexpanded);
    }

    /** The default section, when one is named or there is only one. */
    Optional<String> defaultSection() {
        return defaultSection(placeholders::resolveRequiredPlaceholders);
    }

    private Optional<String> defaultSection(UnaryOperator<String> expand) {
        Map<String, String> properties = new LinkedHashMap<>(unexpanded);
        properties.computeIfPresent("llm4s.defaultProvider", (key, value) -> expand.apply(value));
        return FrameworkConfig.defaultSection(properties);
    }

    /** The default section, its provider and its model, as far as they are known: it never fails. */
    Map<String, String> describeDefault() {
        Map<String, String> details = new LinkedHashMap<>();
        UnaryOperator<String> expand = value -> placeholders.resolvePlaceholders(value).orElse(value);
        defaultSection(expand).ifPresent(section -> {
            details.put("section", section);
            for (String key : List.of("provider", "model")) {
                String value = unexpanded.get(PROVIDERS + section + "." + key);
                if (value != null) {
                    details.put(key, expand.apply(value));
                }
            }
        });
        return details;
    }

    /** The properties for the client of {@code section}: no other section's, whose placeholders may have no value. */
    Map<String, String> forSection(String section) {
        return expanded(key -> !key.startsWith(PROVIDERS) || key.startsWith(PROVIDERS + section + "."));
    }

    /** The properties for the embedding client. */
    Map<String, String> forEmbeddings() {
        return expanded(key -> !key.startsWith(PROVIDERS));
    }

    private Map<String, String> expanded(Predicate<String> wanted) {
        Map<String, String> properties = new LinkedHashMap<>();
        unexpanded.forEach((key, value) -> {
            if (wanted.test(key)) {
                properties.put(key, placeholders.resolveRequiredPlaceholders(value));
            }
        });
        return properties;
    }

    private static Map<String, String> read(Environment environment) {
        List<PropertySource> sources = new ArrayList<>(environment.getPropertySources());
        OrderUtil.sort(sources);

        Map<String, String> named = new LinkedHashMap<>();
        for (PropertySource source : sources) {
            if (!isEnvironment(source)) {
                source.forEach(name -> put(named, name, source.get(name)));
            }
        }

        Map<String, String> properties = new LinkedHashMap<>();
        for (PropertySource source : sources) {
            for (String name : source) {
                put(properties, isEnvironment(source) ? key(name, named) : name, source.get(name));
            }
        }
        return properties;
    }

    private static boolean isEnvironment(PropertySource source) {
        return source.getConvention() == PropertySource.PropertyConvention.ENVIRONMENT_VARIABLE;
    }

    private static void put(Map<String, String> properties, String name, Object value) {
        if (name.startsWith("llm4s.") && value != null) {
            // one spelling for a key, so that a later source replaces an earlier one's: `api-key` is `apiKey`
            var path = FrameworkConfig.hoconPath(name);
            properties.put(path.isDefined() ? path.get().mkString(".") : name, value.toString());
        }
    }

    /** The key the environment variable {@code name} stands for, given the properties of the other sources. */
    private static String key(String name, Map<String, String> named) {
        Matcher inBlock = IN_BLOCK.matcher(name);
        if (!inBlock.matches()) {
            return kebab(name).replaceFirst("^llm4s-(http|embeddings)-", "llm4s.$1.").replaceFirst("^llm4s-", "llm4s.");
        }
        String block = "llm4s." + inBlock.group(1).toLowerCase(Locale.ROOT) + ".";
        String rest = inBlock.group(2);
        String section = named.keySet().stream()
            .filter(key -> key.startsWith(block) && key.indexOf('.', block.length()) > 0)
            .map(key -> key.substring(block.length(), key.indexOf('.', block.length())))
            .filter(known -> rest.startsWith(variable(known) + "_"))
            .max((a, b) -> Integer.compare(a.length(), b.length()))
            .orElseGet(() -> rest.substring(0, rest.indexOf('_')).toLowerCase(Locale.ROOT));
        return block + section + "." + kebab(rest.substring(section.length() + 1));
    }

    private static String variable(String section) {
        return section.replace('-', '_').toUpperCase(Locale.ROOT);
    }

    private static String kebab(String variable) {
        return variable.toLowerCase(Locale.ROOT).replace('_', '-');
    }
}
