package org.llm4s.spring.aiservices.tools;

import org.llm4s.javaapi.services.UserMessage;
import org.llm4s.spring.AiService;

/** A service whose tools come from a bean of the context. */
@AiService(tools = WeatherTools.class)
public interface Forecaster {
    String forecast(@UserMessage String question);
}
