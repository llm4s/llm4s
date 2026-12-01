package org.llm4s.spring.aiservices.broken;

import org.llm4s.spring.AiService;

/** A method with no user message, which the builder refuses: the context must fail to start, naming it. */
@AiService
public interface Broken {
    String answer(String question);
}
