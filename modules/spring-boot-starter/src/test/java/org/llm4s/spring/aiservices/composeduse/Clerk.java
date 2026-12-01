package org.llm4s.spring.aiservices.composeduse;

import org.llm4s.javaapi.services.UserMessage;
import org.llm4s.spring.aiservices.composed.Assistant;

/** Annotated through the composed {@link Assistant} only, in a package of its own: it is not a service. */
@Assistant
public interface Clerk {
    String file(@UserMessage String request);
}
