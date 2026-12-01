package org.llm4s.spring.aiservices.clash.a;

import org.llm4s.javaapi.services.UserMessage;
import org.llm4s.spring.AiService;

/** One of two services with the same simple name, in different packages: both must be built. */
@AiService
public interface Helper {
    String help(@UserMessage String question);
}
