package org.llm4s.quarkus.test;

import static org.junit.jupiter.api.Assertions.fail;

import io.quarkus.test.QuarkusExtensionTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.images.builder.Transferable;

/** A healthy server with an Ollama command that takes longer than the configured pull timeout. */
@EnabledIfSystemProperty(named = "llm4s.test.ollama-dev-services", matches = "true")
class OllamaDevServicesTimeoutTest {

    private static final String IMAGE_PROPERTY = "llm4s-test.slow-ollama-image";

    @RegisterExtension
    static final QuarkusExtensionTest app = new QuarkusExtensionTest()
        .setBeforeAllCustomizer(() -> {
            var image = new ImageFromDockerfile()
                .withFileFromTransferable("fixture/bin/ollama", Transferable.of("#!/bin/sh\nexec sleep 120\n", 0100755))
                .withFileFromString("fixture/www/api/tags", "{}")
                .withDockerfileFromBuilder(builder -> builder.from("python:3.11-slim")
                    .copy("fixture/", "/usr/local/")
                    .cmd("python", "-m", "http.server", "11434", "--directory", "/usr/local/www")
                    .build());
            System.setProperty(IMAGE_PROPERTY, image.get());
        })
        .setAfterAllCustomizer(() -> System.clearProperty(IMAGE_PROPERTY))
        .overrideConfigKey("quarkus.devservices.timeout", "5s")
        .overrideConfigKey("llm4s.ollama.devservices.image-name", "${" + IMAGE_PROPERTY + "}")
        .overrideConfigKey("llm4s.ollama.devservices.model", "slow-model")
        .assertException(failure -> Failures.assertMessageNames(
            failure, "timed out pulling model 'slow-model' after PT5S", "quarkus.devservices.timeout"));

    @Test
    void aPullThatExceedsTheDevServicesTimeoutFailsStartup() {
        fail("startup should have failed");
    }
}
