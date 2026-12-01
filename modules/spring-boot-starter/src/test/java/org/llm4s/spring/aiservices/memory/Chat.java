package org.llm4s.spring.aiservices.memory;

import org.llm4s.javaapi.services.MemoryId;
import org.llm4s.javaapi.services.UserMessage;
import org.llm4s.spring.AiService;

/** A service that keeps each conversation in the context's {@code chatStore} bean. */
@AiService(memoryStore = "chatStore")
public interface Chat {
    String chat(@MemoryId String conversation, @UserMessage String message);
}
