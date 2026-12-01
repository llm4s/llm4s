// The controller of docs/guide/spring-boot.md ("AI services") that injects TravelAssistant, run by SpringBootGuideSpec.
// From the first annotation to the closing brace it is the guide's snippet word for word (the spec checks that).
package org.llm4s.spring.guide;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class TravelController {
    private final TravelAssistant assistant;

    public TravelController(TravelAssistant assistant) {
        this.assistant = assistant;
    }

    @PostMapping("/travel")
    public String ask(@RequestBody String question) {
        return assistant.answer(question);
    }
}
