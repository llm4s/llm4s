package org.llm4s.spring.aiservices.app;

import org.llm4s.javaapi.services.SystemMessage;
import org.llm4s.javaapi.services.UserMessage;
import org.llm4s.spring.AiService;

/** The simplest service: found in the application's own package, with no setting. */
@AiService
public interface Greeter {
    @SystemMessage("You greet people.")
    String greet(@UserMessage String name);
}
