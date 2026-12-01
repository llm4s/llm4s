package org.llm4s.spring.aiservices.badtool;

import org.llm4s.javaapi.services.UserMessage;
import org.llm4s.spring.AiService;

/** A service whose tools bean has no {@code @Tool} method: the builder refuses it, so the bean reached it. */
@AiService(tools = NoTools.class)
public interface Advisor {
    String advise(@UserMessage String question);
}
