package org.llm4s.quarkus.deployment;

import com.github.dockerjava.api.command.InspectContainerResponse;
import io.quarkus.bootstrap.classloading.QuarkusClassLoader;
import io.quarkus.deployment.IsDevServicesSupportedByLaunchMode;
import io.quarkus.deployment.annotations.BuildProducer;
import io.quarkus.deployment.annotations.BuildStep;
import io.quarkus.deployment.builditem.DevServicesResultBuildItem;
import io.quarkus.deployment.builditem.DockerStatusBuildItem;
import io.quarkus.deployment.builditem.Startable;
import io.quarkus.deployment.dev.devservices.DevServicesConfig;
import java.io.IOException;
import java.util.Map;
import org.eclipse.microprofile.config.ConfigProvider;
import org.jboss.logging.Logger;
import org.llm4s.javaapi.FrameworkConfig;
import org.llm4s.quarkus.runtime.Llm4sProperties;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

class OllamaDevServicesProcessor {

    private static final Logger LOG = Logger.getLogger(OllamaDevServicesProcessor.class);
    private static final String CONFIG_PREFIX = "llm4s.ollama.devservices.";
    private static final String OLLAMA_MODULE = "org.llm4s.llmconnect.provider.Llm4sOllamaModule";
    private static final String DEFAULT_IMAGE = "ollama/ollama:0.13.5";
    private static final String DEFAULT_MODEL = "smollm2:135m-instruct-q4_K_M";
    private static final int OLLAMA_PORT = 11434;

    @BuildStep(onlyIf = { IsDevServicesSupportedByLaunchMode.class, DevServicesConfig.Enabled.class })
    OllamaDevServiceBuildItem ollama(DockerStatusBuildItem docker, BuildProducer<DevServicesResultBuildItem> services) {
        var config = ConfigProvider.getConfig();
        if (!config.getOptionalValue(CONFIG_PREFIX + "enabled", Boolean.class).orElse(true)
            || !QuarkusClassLoader.isClassPresentAtRuntime(OLLAMA_MODULE)) {
            return null;
        }

        var properties = Llm4sProperties.of(config);
        if (!FrameworkConfig.sections(properties).isEmpty() || FrameworkConfig.defaultSection(properties).isPresent()) {
            return null;
        }
        if (!docker.isContainerRuntimeAvailable()) {
            LOG.warn("Ollama Dev Services needs a container runtime. Start Docker or Podman, or configure an "
                + "explicit llm4s.providers.<section> for an existing provider.");
            return null;
        }

        var settings = new OllamaSettings(
            config.getOptionalValue(CONFIG_PREFIX + "image-name", String.class).orElse(DEFAULT_IMAGE),
            config.getOptionalValue(CONFIG_PREFIX + "model", String.class).orElse(DEFAULT_MODEL));
        var service = new OllamaDevServiceBuildItem(settings.model());
        services.produce(DevServicesResultBuildItem.owned()
            .feature(Llm4sProcessor.FEATURE)
            .description("Ollama")
            .serviceConfig(settings)
            .startable(() -> new OllamaContainer(settings.imageName(), settings.model()))
            .config(service.providerProperties())
            .configProvider(Map.of(OllamaDevServiceBuildItem.PREFIX + "base-url", OllamaContainer::getConnectionInfo))
            .build());
        return service;
    }

    private record OllamaSettings(String imageName, String model) {
    }

    private static final class OllamaContainer extends GenericContainer<OllamaContainer> implements Startable {

        private final String model;

        OllamaContainer(String imageName, String model) {
            super(DockerImageName.parse(imageName));
            this.model = model;
            withExposedPorts(OLLAMA_PORT);
            waitingFor(Wait.forHttp("/api/tags").forPort(OLLAMA_PORT));
        }

        @Override
        protected void containerIsStarted(InspectContainerResponse containerInfo) {
            // Finish pulling the model before Quarkus publishes the connection settings.
            LOG.infof("Pulling Ollama Dev Services model %s", model);
            try {
                var result = execInContainer("ollama", "pull", model);
                if (result.getExitCode() != 0) {
                    throw new IllegalStateException("Ollama Dev Services could not pull " + model + ": "
                        + result.getStderr().strip());
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while pulling the Ollama Dev Services model " + model, e);
            } catch (IOException e) {
                throw new IllegalStateException("Ollama Dev Services could not pull " + model, e);
            }
        }

        @Override
        public String getConnectionInfo() {
            return "http://" + getHost() + ":" + getMappedPort(OLLAMA_PORT);
        }

        @Override
        public void close() {
            super.close();
        }
    }
}
