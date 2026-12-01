package org.llm4s.spring.aiservices.chain;

import org.llm4s.javaapi.services.UserMessage;
import org.llm4s.spring.AiService;

/** The top of a chain of three services: the only one of them made primary. */
@AiService
public interface Root {
    String ask(@UserMessage String question);
}
