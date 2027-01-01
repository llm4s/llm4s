package org.llm4s.micronaut;

import io.micronaut.context.annotation.EachProperty;
import io.micronaut.context.annotation.Parameter;
import io.micronaut.context.exceptions.DisabledBeanException;
import io.micronaut.core.naming.NameUtils;

/** A section of {@code llm4s.providers}, one bean for each, named as Micronaut spells it ({@code bigOne: big-one}). */
@EachProperty("llm4s.providers")
class Llm4sSection {

    private final String name;

    Llm4sSection(@Parameter String name, Llm4sProperties properties) {
        // Micronaut also finds the readings of an environment variable that name no section: see Llm4sProperties.
        this.name = properties.sections().stream()
            .filter(section -> NameUtils.hyphenate(section).equals(NameUtils.hyphenate(name)))
            .findFirst()
            .orElseThrow(() -> new DisabledBeanException("llm4s.providers." + name + " is not a section"));
    }

    /** The section's name as the configuration spells it. */
    String name() {
        return name;
    }
}
