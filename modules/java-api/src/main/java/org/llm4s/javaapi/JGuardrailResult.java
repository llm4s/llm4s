package org.llm4s.javaapi;

import java.util.Objects;
import java.util.Optional;

/**
 * What a {@link JGuardrailCheck} decided about a text (#4500): {@link #pass()}, {@link #block(String)} or
 * {@link #replace(String)}.
 *
 * <p>A value: two are equal when they decide the same, so a test of a check can compare them. {@code toString} prints
 * the reason or the replacement, which may quote the text checked. Not {@code Serializable}.
 */
public final class JGuardrailResult {

  private static final JGuardrailResult PASS = new JGuardrailResult(null, null);

  private final String reason;
  private final String replacement;

  JGuardrailResult(String reason, String replacement) {
    this.reason = reason;
    this.replacement = replacement;
  }

  /** The text goes on unchanged. */
  public static JGuardrailResult pass() {
    return PASS;
  }

  /**
   * The text is refused: the turn ends {@code BLOCKED}, and {@code status().reason()} includes {@code reason}.
   *
   * @throws NullPointerException when {@code reason} is {@code null}
   */
  public static JGuardrailResult block(String reason) {
    return new JGuardrailResult(Objects.requireNonNull(reason, "reason"), null);
  }

  /**
   * The text goes on as {@code text}: the next guardrail checks it, and it is what the model is sent, for a query, or
   * what the turn answers, for an answer. A replaced query's original is never stored. A replaced answer's stays in the
   * thread's earlier checkpoints, written before output guardrails run, though not in the conversation. With a
   * blank {@code text} the turn is a failed result, of kind {@code VALIDATION}.
   *
   * @throws NullPointerException when {@code text} is {@code null}
   */
  public static JGuardrailResult replace(String text) {
    return new JGuardrailResult(null, Objects.requireNonNull(text, "text"));
  }

  /** Why the text was refused; empty unless it was. */
  public Optional<String> reason() {
    return Optional.ofNullable(reason);
  }

  /** The text to go on with in place of the one checked; empty unless there is one. */
  public Optional<String> replacement() {
    return Optional.ofNullable(replacement);
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof JGuardrailResult that
        && Objects.equals(reason, that.reason)
        && Objects.equals(replacement, that.replacement);
  }

  @Override
  public int hashCode() {
    return Objects.hash(reason, replacement);
  }

  @Override
  public String toString() {
    if (reason != null) {
      return "JGuardrailResult.block(" + reason + ")";
    }
    return replacement != null ? "JGuardrailResult.replace(" + replacement + ")" : "JGuardrailResult.pass()";
  }
}
