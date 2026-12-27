package org.llm4s.samples.java;

import java.util.List;
import org.llm4s.javaapi.FakeLlmClient;
import org.llm4s.javaapi.JAgent;
import org.llm4s.javaapi.JAgentResult;
import org.llm4s.javaapi.JGuardrails;
import org.llm4s.javaapi.Llm4s;

/**
 * Run a Java support agent through a follow-up conversation and a blocked input
 * using a scripted model, without an API key or network access.
 */

public final class JavaAgentOfflineExample {

  private JavaAgentOfflineExample() {}

  public static List<JAgentResult> runTurns(FakeLlmClient fake) {
    JAgent agent = Llm4s.agentBuilder("support", fake.client())
        .systemPrompt("You are a support assistant. Answer in JSON.")
        .inputGuardrails(List.of(
            JGuardrails.length(1, 200),
            JGuardrails.regex("\\?$", "Ask a question ending in a question mark.")))
        .outputGuardrails(List.of(JGuardrails.json()))
        .build()
        .get();

    JAgentResult first = agent.run("How do I reset my password?").get();
    printTurn(first, fake.callCount());

    JAgentResult followUp =
        agent.continueConversation(first, "What if the reset email never arrives?").get();
    printTurn(followUp, fake.callCount());

    // Ends in '?' so only the length guardrail should block this input.
    JAgentResult blocked = agent.run("x".repeat(200) + "?").get();
    printTurn(blocked, fake.callCount());

    return List.of(first, followUp, blocked);
  }

  private static void printTurn(JAgentResult turn, int calls) {
    String detail = turn.status().guardrail()
        .map(name -> name + ": " + turn.status().reason().orElse(""))
        .orElseGet(() -> turn.answer().orElse(""));
    System.out.println(turn.status().kind() + " | " + detail + " | model calls: " + calls);
  }

  public static void main(String[] args) {
    FakeLlmClient fake = FakeLlmClient.builder()
        .reply("{\"answer\":\"Use the password reset link.\"}")
        .reply("{\"answer\":\"Check your spam folder.\"}")
        .build();

    try {
      runTurns(fake);
    } finally {
      fake.client().close();
    }
  }
}