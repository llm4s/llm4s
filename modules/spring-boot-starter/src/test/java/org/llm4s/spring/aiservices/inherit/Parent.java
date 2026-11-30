package org.llm4s.spring.aiservices.inherit;

import org.llm4s.javaapi.services.UserMessage;
import org.llm4s.spring.AiService;

/** A service that another service extends; scanned after it (alphabetically), it must still be built. */
@AiService
public interface Parent {
    String ask(@UserMessage String question);
}
