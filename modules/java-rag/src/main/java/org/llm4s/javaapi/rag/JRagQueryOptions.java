package org.llm4s.javaapi.rag;

import java.util.Objects;

/**
 * How one {@link JRag} search or question retrieves (#3022): a metadata filter, a minimum score and how many chunks,
 * for {@code search}, {@code ask} and {@code askStream}.
 *
 * <pre>{@code
 * JRagQueryOptions options = JRagQueryOptions.defaults()
 *     .filter(JRagFilter.equalTo("lang", "en"))
 *     .minScore(0.75)
 *     .topK(3);
 * JRagAnswer answer = rag.ask("How long do refunds take?", options).get();
 * }</pre>
 *
 * <p>Immutable: every method returns new options, so one can be shared. A setter never throws: a value out of range
 * makes the call it is given to a failed result of kind {@code VALIDATION}. A value: two are equal when every option
 * is.
 */
public final class JRagQueryOptions {

  private static final JRagQueryOptions DEFAULTS = new JRagQueryOptions(null, null, null, null);

  final Integer topK;
  final Double minScore;
  final JRagFilter filter;
  final String noContextAnswer;

  private JRagQueryOptions(Integer topK, Double minScore, JRagFilter filter, String noContextAnswer) {
    this.topK = topK;
    this.minScore = minScore;
    this.filter = filter;
    this.noContextAnswer = noContextAnswer;
  }

  /** Every option at its default: the builder's {@code topK}, no filter, no minimum score. */
  public static JRagQueryOptions defaults() {
    return DEFAULTS;
  }

  /** At most {@code topK} chunks, at least 1, instead of the builder's. */
  public JRagQueryOptions topK(int topK) {
    return new JRagQueryOptions(topK, minScore, filter, noContextAnswer);
  }

  /**
   * Only chunks at least this similar to the question, from 0 to 1: the vector similarity {@code (1 + cos) / 2},
   * the scale every store scores on, so 0.5 is an unrelated chunk and 1 one that points the same way as the
   * question. It is not a source's {@code score()}, which is the fused score. A chunk only the keyword search found
   * has no vector similarity and is left out; with {@link JRagFusion#keywordOnly()} a minimum score is a failed result
   * of kind {@code VALIDATION}.
   */
  public JRagQueryOptions minScore(double minScore) {
    return new JRagQueryOptions(topK, minScore, filter, noContextAnswer);
  }

  /** Only chunks whose metadata matches {@code filter}; {@code null} for none. */
  public JRagQueryOptions filter(JRagFilter filter) {
    return new JRagQueryOptions(topK, minScore, filter, noContextAnswer);
  }

  /**
   * The answer {@code ask} gives, without asking the model, when no chunk is found; {@code null} for the default,
   * which says nothing relevant was found.
   */
  public JRagQueryOptions noContextAnswer(String answer) {
    return new JRagQueryOptions(topK, minScore, filter, answer);
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof JRagQueryOptions that
        && Objects.equals(topK, that.topK)
        && Objects.equals(minScore, that.minScore)
        && Objects.equals(filter, that.filter)
        && Objects.equals(noContextAnswer, that.noContextAnswer);
  }

  @Override
  public int hashCode() {
    return Objects.hash(topK, minScore, filter, noContextAnswer);
  }

  @Override
  public String toString() {
    return "JRagQueryOptions(topK="
        + (topK == null ? "default" : topK)
        + ", minScore="
        + (minScore == null ? "none" : minScore)
        + ", filter="
        + (filter == null ? "none" : filter)
        + ", noContextAnswer="
        + (noContextAnswer == null ? "default" : "set")
        + ")";
  }
}
