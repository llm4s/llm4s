package org.llm4s.javaapi.rag;

import java.util.Objects;

/**
 * How {@link JRag} searches, for {@link JRagBuilder#fusion(JRagFusion)} (#3021): the vector search, the keyword search,
 * or both with their results fused. The default is {@link #rrf()}.
 *
 * <p>A value: two are equal when they name the same strategy with the same parameters. Not {@code Serializable}.
 * Built only by its factories, which never throw: a parameter out of range makes the builder's {@code build()} a
 * failed result of kind {@code VALIDATION}.
 */
public final class JRagFusion {

  enum Kind {
    RRF,
    WEIGHTED,
    VECTOR_ONLY,
    KEYWORD_ONLY
  }

  final Kind kind;
  final int k;
  final double vectorWeight;
  final double keywordWeight;

  private JRagFusion(Kind kind, int k, double vectorWeight, double keywordWeight) {
    this.kind = kind;
    this.k = k;
    this.vectorWeight = vectorWeight;
    this.keywordWeight = keywordWeight;
  }

  /** Reciprocal rank fusion with the usual constant, 60: each chunk scores by its rank in each search. */
  public static JRagFusion rrf() {
    return rrf(60);
  }

  /**
   * Reciprocal rank fusion: each chunk scores the sum of {@code 1 / (k + rank)} over the searches, {@code k} at least 0.
   * {@code k = 0} scores each hit {@code 1 / rank}.
   */
  public static JRagFusion rrf(int k) {
    return new JRagFusion(Kind.RRF, k, 0, 0);
  }

  /**
   * Each search's scores brought to one scale and combined with these weights, finite, not negative and not both 0.
   */
  public static JRagFusion weighted(double vectorWeight, double keywordWeight) {
    return new JRagFusion(Kind.WEIGHTED, 0, vectorWeight, keywordWeight);
  }

  /** The vector search alone. */
  public static JRagFusion vectorOnly() {
    return new JRagFusion(Kind.VECTOR_ONLY, 0, 0, 0);
  }

  /**
   * The keyword search alone: no query embedding, and no vector score for {@link JRagQueryOptions#minScore(double)}
   * to compare with.
   */
  public static JRagFusion keywordOnly() {
    return new JRagFusion(Kind.KEYWORD_ONLY, 0, 0, 0);
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof JRagFusion that
        && kind == that.kind
        && k == that.k
        && Double.compare(vectorWeight, that.vectorWeight) == 0
        && Double.compare(keywordWeight, that.keywordWeight) == 0;
  }

  @Override
  public int hashCode() {
    return Objects.hash(kind, k, vectorWeight, keywordWeight);
  }

  @Override
  public String toString() {
    return switch (kind) {
      case RRF -> "JRagFusion(rrf " + k + ")";
      case WEIGHTED -> "JRagFusion(weighted " + vectorWeight + "/" + keywordWeight + ")";
      case VECTOR_ONLY -> "JRagFusion(vector only)";
      case KEYWORD_ONLY -> "JRagFusion(keyword only)";
    };
  }
}
