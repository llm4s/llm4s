package org.llm4s.spring;

import java.lang.reflect.Method;
import org.llm4s.annotation.Experimental;
import org.springframework.boot.testcontainers.service.connection.ContainerConnectionDetailsFactory;
import org.springframework.boot.testcontainers.service.connection.ContainerConnectionSource;
import org.testcontainers.ollama.OllamaContainer;

/**
 * Spring Boot {@code @ServiceConnection} factory for Testcontainers' {@link OllamaContainer}
 * (including {@code org.llm4s.testcontainers.OllamaLlm4sContainer}).
 *
 * <p>Registered in {@code META-INF/spring.factories} so adding {@code @ServiceConnection} to an
 * {@link OllamaContainer} bean in a {@code @Testcontainers} or {@code @TestConfiguration} class
 * configures llm4s's {@code JLlmClient} automatically.
 *
 * <p>When the container exposes a {@code getModel(): String} method (as
 * {@code OllamaLlm4sContainer} does), its model is picked up automatically so no {@code llm4s.model}
 * property is required.
 *
 * <p>Experimental: the shape may change after a release of feedback.
 */
@Experimental
public final class OllamaContainerConnectionDetailsFactory
    extends ContainerConnectionDetailsFactory<OllamaContainer, OllamaConnectionDetails> {

  @Override
  protected OllamaConnectionDetails getContainerConnectionDetails(
      ContainerConnectionSource<OllamaContainer> source) {
    return new OllamaContainerConnectionDetails(source);
  }

  /** Reads {@code getModel(): String} reflectively with no dependency on {@code llm4s-testcontainers}. */
  static String extractModel(Object container) {
    if (container == null) {
      return null;
    }
    try {
      Method method = container.getClass().getMethod("getModel");
      Object value = method.invoke(container);
      if (value instanceof String s && !s.trim().isEmpty()) {
        return s.trim();
      }
      return null;
    } catch (ReflectiveOperationException ignored) {
      return null;
    }
  }

  private static final class OllamaContainerConnectionDetails
      extends ContainerConnectionDetailsFactory.ContainerConnectionDetails<OllamaContainer>
      implements OllamaConnectionDetails {

    private OllamaContainerConnectionDetails(ContainerConnectionSource<OllamaContainer> source) {
      super(source);
    }

    @Override
    public String getBaseUrl() {
      return getContainer().getEndpoint();
    }

    @Override
    public String getModel() {
      return extractModel(getContainer());
    }
  }
}
