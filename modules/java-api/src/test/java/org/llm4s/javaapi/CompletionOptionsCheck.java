package org.llm4s.javaapi;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;

import org.llm4s.llmconnect.model.Conversation;

/**
 * {@link JCompletionOptions} from real Java source, compiled by sbt against the module's public API and driven by
 * {@code JCompletionOptionsSpec}, which checks the core {@code CompletionOptions} each one becomes. Nothing here
 * names a Scala type.
 */
final class CompletionOptionsCheck {

  private CompletionOptionsCheck() {}

  /** Every setting the builder has, set once. */
  static JCompletionOptions everySetting() {
    return JCompletionOptions.builder()
        .temperature(0.2)
        .topP(0.9)
        .maxTokens(512)
        .presencePenalty(0.5)
        .frequencyPenalty(-0.5)
        .reasoning(JReasoningEffort.HIGH)
        .thinking(JThinking.budget(4096))
        .serviceTier(JServiceTier.FLEX)
        .build();
  }

  /** Every setting, set through {@code Optional}, {@code OptionalInt} and {@code OptionalDouble}. */
  static JCompletionOptions throughOptionals() {
    return JCompletionOptions.builder()
        .temperature(OptionalDouble.of(0.3))
        .topP(OptionalDouble.of(0.8))
        .presencePenalty(OptionalDouble.of(0.1))
        .frequencyPenalty(OptionalDouble.of(-0.1))
        .maxTokens(OptionalInt.of(256))
        .reasoning(Optional.of(JReasoningEffort.LOW))
        .thinking(Optional.of(JThinking.adaptive()))
        .serviceTier(Optional.of(JServiceTier.PRIORITY))
        .build();
  }

  /** {@code options} with every setting cleared by an empty {@code Optional}. */
  static JCompletionOptions cleared(JCompletionOptions options) {
    return options.toBuilder()
        .temperature(OptionalDouble.empty())
        .topP(OptionalDouble.empty())
        .presencePenalty(OptionalDouble.empty())
        .frequencyPenalty(OptionalDouble.empty())
        .maxTokens(OptionalInt.empty())
        .reasoning(Optional.empty())
        .thinking(Optional.empty())
        .serviceTier(Optional.empty())
        .build();
  }

  /** Sends {@code options} with a one-message conversation. */
  static LlmResult<String> send(JLlmClient client, JCompletionOptions options) {
    Conversation conversation = ConversationBuilder.create().user("What is 2+2?").build();
    return client.complete(conversation, options);
  }

  /** What the accessors read back, with Java types only. */
  static List<String> readBack(JCompletionOptions options) {
    List<String> log = new ArrayList<>();
    OptionalDouble temperature = options.temperature();
    OptionalDouble topP = options.topP();
    OptionalInt maxTokens = options.maxTokens();
    OptionalDouble presencePenalty = options.presencePenalty();
    OptionalDouble frequencyPenalty = options.frequencyPenalty();
    Optional<JReasoningEffort> reasoning = options.reasoning();
    Optional<JThinking> thinking = options.thinking();
    Optional<JServiceTier> serviceTier = options.serviceTier();
    log.add("temperature:" + (temperature.isPresent() ? String.valueOf(temperature.getAsDouble()) : "none"));
    log.add("topP:" + (topP.isPresent() ? String.valueOf(topP.getAsDouble()) : "none"));
    log.add("maxTokens:" + (maxTokens.isPresent() ? String.valueOf(maxTokens.getAsInt()) : "none"));
    log.add("presencePenalty:" + (presencePenalty.isPresent() ? String.valueOf(presencePenalty.getAsDouble()) : "none"));
    log.add("frequencyPenalty:" + (frequencyPenalty.isPresent() ? String.valueOf(frequencyPenalty.getAsDouble()) : "none"));
    log.add("reasoning:" + reasoning.map(CompletionOptionsCheck::describe).orElse("none"));
    log.add("thinking:" + thinking.map(JThinking::toString).orElse("none"));
    log.add("serviceTier:" + serviceTier.map(JServiceTier::name).orElse("none"));
    return log;
  }

  /** A {@code switch} over the reasoning levels covers every one. */
  static String describe(JReasoningEffort effort) {
    return switch (effort) {
      case MINIMAL -> "minimal";
      case LOW -> "low";
      case MEDIUM -> "medium";
      case HIGH -> "high";
      case XHIGH -> "xhigh";
      case MAX -> "max";
    };
  }

  /** Each thinking mode, built and read back from Java. */
  static List<String> thinkingModes() {
    List<String> log = new ArrayList<>();
    JThinking off = JThinking.off();
    JThinking adaptive = JThinking.adaptive();
    JThinking budget = JThinking.budget(8000);
    log.add("off:" + off.isOff() + "," + off.isAdaptive() + "," + off.budgetTokens().isPresent());
    log.add("adaptive:" + adaptive.isOff() + "," + adaptive.isAdaptive() + "," + adaptive.budgetTokens().isPresent());
    log.add("budget:" + budget.isOff() + "," + budget.isAdaptive() + "," + budget.budgetTokens().getAsInt());
    return log;
  }

  /** The message of the {@code IllegalArgumentException} a budget of {@code tokens} throws, caught in Java. */
  static String rejectedBudget(int tokens) {
    try {
      JThinking.budget(tokens);
      return "accepted";
    } catch (IllegalArgumentException e) {
      return e.getMessage();
    }
  }

  /** A builder is immutable: two options built from one base do not affect each other or it. */
  static List<JCompletionOptions> forked() {
    JCompletionOptions.Builder base = JCompletionOptions.builder().temperature(0.1);
    JCompletionOptions brief = base.maxTokens(16).build();
    JCompletionOptions careful = base.reasoning(JReasoningEffort.MEDIUM).build();
    List<JCompletionOptions> all = new ArrayList<>();
    all.add(base.build());
    all.add(brief);
    all.add(careful);
    return all;
  }

  /** The message of the {@code IllegalArgumentException} a negative temperature throws, caught in Java. */
  static String rejectedTemperature() {
    try {
      JCompletionOptions.builder().temperature(-1.0);
      return "accepted";
    } catch (IllegalArgumentException e) {
      return e.getMessage();
    }
  }
}
