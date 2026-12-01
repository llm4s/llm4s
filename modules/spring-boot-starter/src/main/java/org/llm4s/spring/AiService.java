package org.llm4s.spring;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.llm4s.annotation.Experimental;

/**
 * Marks an AI service interface for the starter to build and register as a bean (#2784): annotate the interface, and
 * inject it where it is needed, with no {@code @Bean} method of your own.
 *
 * <pre>{@code
 * @AiService(tools = OrderTools.class)
 * public interface SupportAssistant {
 *     @SystemMessage("You answer questions about orders.")
 *     String answer(@UserMessage String question);
 * }
 * }</pre>
 *
 * <p>The starter looks for annotated interfaces in the application's packages (those of its
 * {@code @SpringBootApplication} class), or in {@code llm4s.ai-services.base-packages} when that is set, and builds each
 * with {@code Llm4s.aiService(type)}, the application's {@code JLlmClient} bean, the {@link #tools()} beans and the
 * {@link #memoryStore()} bean. A mistake in the interface fails the application's startup, naming the method.
 * {@code llm4s.ai-services.enabled=false} turns the discovery off. With {@code spring.main.lazy-initialization=true} a
 * service is built when first injected, so a mistake fails then rather than at startup.
 *
 * <p>Your own bean of the service's type replaces it, when it is defined before the starter's auto-configuration runs
 * (in your configuration classes, or an auto-configuration ordered before {@code Llm4sAiServicesAutoConfiguration}). An
 * interface that another {@code @AiService} extends, and that extends none itself, gets a primary bean, so injecting it
 * by type picks it rather than the other service.
 *
 * <p>Experimental, as {@code AiServiceBuilder} is: the shape may change after a release of feedback.
 */
@Experimental
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface AiService {

  /**
   * The beans the model may call as tools, by type: each must be the type of exactly one bean in the context, an
   * object whose public {@code @Tool} methods become tools (or a {@code JTool}). None by default.
   */
  Class<?>[] tools() default {};

  /**
   * The name of the {@code ChatMemoryStore} bean that keeps the conversations of {@code @MemoryId} methods. Empty, the
   * default, keeps them in memory, one store per service, as {@code AiServiceBuilder} does.
   */
  String memoryStore() default "";
}
