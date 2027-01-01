package org.llm4s.javaapi.usage;

import java.nio.file.Path;
import java.util.List;

import org.llm4s.javaapi.JAgent;
import org.llm4s.javaapi.JCheckpointStore;
import org.llm4s.javaapi.JCheckpointers;
import org.llm4s.javaapi.JLlmClient;
import org.llm4s.javaapi.JMessage;
import org.llm4s.javaapi.Llm4s;

/**
 * A Java service that stops and starts again, and continues its conversations by their ids (#4499). It uses the public
 * API only and keeps nothing between two calls but the file. Driven by {@code JCheckpointersSpec}.
 */
public final class ConversationRestartCheck {
  private ConversationRestartCheck() {}

  /**
   * What one process does: opens the store in {@code file}, builds the agent, runs one turn of the conversation {@code
   * id} and closes the store. Returns the whole conversation after that turn.
   */
  public static List<String> oneProcess(Path file, JLlmClient client, String id, String query) {
    try (JCheckpointStore store = JCheckpointers.sqlite(file).get()) {
      JAgent agent = Llm4s.agentBuilder("support", client)
          .checkpointer(store.checkpointer())
          .build()
          .get();
      return agent.run(id, query).get().messages().stream().map(JMessage::content).toList();
    }
  }
}
