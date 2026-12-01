package org.llm4s.spring.aiservices.tools;

import org.llm4s.javaapi.Param;
import org.llm4s.javaapi.Tool;

/** The tool the scripted model asks for; registered as a bean by the spec. */
public class WeatherTools {
    @Tool(name = "weather", description = "The weather in a city")
    public String weather(@Param(name = "city", description = "City name") String city) {
        return "sunny in " + city;
    }
}
