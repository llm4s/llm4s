package org.llm4s.javaapi.reactor;

import java.util.Objects;
import org.llm4s.agent.graph.StreamEvent;
import org.llm4s.javaapi.JAgentResult;

/** One event from an agent turn, followed by its completed result. */
public sealed interface AgentTurnEvent permits AgentTurnEvent.Event, AgentTurnEvent.Complete {

  /** An ordered event from the turn, including any {@link StreamEvent.LiveGap}. */
  record Event(StreamEvent event) implements AgentTurnEvent {
    public Event {
      Objects.requireNonNull(event, "event must not be null");
    }
  }

  /** The turn result, emitted after its last stream event. */
  record Complete(JAgentResult result) implements AgentTurnEvent {
    public Complete {
      Objects.requireNonNull(result, "result must not be null");
    }
  }
}
