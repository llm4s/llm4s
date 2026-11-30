// An AI service of docs/guide/spring-boot.md ("AI services"), built by the starter in SpringBootGuideSpec. From the import
// of SystemMessage to the closing brace it is the guide's snippet word for word (the spec checks that), so change the
// guide and this file together.
package org.llm4s.spring.guide;

import org.llm4s.spring.WeatherTools;
import org.llm4s.javaapi.services.SystemMessage;
import org.llm4s.javaapi.services.UserMessage;
import org.llm4s.spring.AiService;

@AiService(tools = WeatherTools.class)
public interface TravelAssistant {
    @SystemMessage("You help people plan trips.")
    String answer(@UserMessage String question);
}
