package org.llm4s.javaapi;

/**
 * The body of a guardrail written in Java, for {@code JGuardrails.custom(name, check)} (#4500): it reads an agent's
 * query, or its final answer, and says whether the text passes, is refused or is replaced.
 *
 * <p>A check runs on the thread of the turn, and one agent may run several turns at once, so it must be thread-safe.
 */
@FunctionalInterface
public interface JGuardrailCheck {

  /**
   * Checks {@code text}. A check that throws (a stack overflow in a regular expression included), or returns
   * {@code null}, lets nothing through: the turn is a failed result, not a {@code BLOCKED} one, since the check could
   * not decide. An {@link LlmException} counts as the error it carries, as in a Scala guardrail: a validation or
   * content-filter error is a refusal and blocks the turn.
   *
   * @param text the query or the answer, as the guardrails before this one left it; never {@code null}
   */
  JGuardrailResult check(String text) throws Exception;
}
