package org.llm4s.javaapi.rag;

import java.util.Objects;

/**
 * Whether and how {@link JRag} reorders the chunks a search found before answering from them, for
 * {@link JRagBuilder#reranker(JRagReranker)} (#3021). The default is {@link #none()}. A reranker gets more candidates
 * than {@code topK}, {@link #candidates(int)} of them (20 by default), and keeps the {@code topK} it ranks best.
 *
 * <p>A value: two are equal when they name the same reranker with the same model and candidates. Not
 * {@code Serializable}. Built only by its factories, which never throw: a value out of range makes the builder's
 * {@code build()} a failed result of kind {@code VALIDATION}.
 */
public final class JRagReranker {

  enum Kind {
    NONE,
    LLM,
    COHERE
  }

  final Kind kind;
  final String model;
  final Integer candidates;

  private JRagReranker(Kind kind, String model, Integer candidates) {
    this.kind = kind;
    this.model = model;
    this.candidates = candidates;
  }

  /** No reranking: the search's own order. */
  public static JRagReranker none() {
    return new JRagReranker(Kind.NONE, null, null);
  }

  /**
   * The builder's chat client ({@code llm}) judges each candidate's relevance to the question: one model call per
   * search. Without a chat client, {@code build()} is a failed result of kind {@code CONFIGURATION}.
   */
  public static JRagReranker llm() {
    return new JRagReranker(Kind.LLM, null, null);
  }

  /**
   * Cohere's reranking API, with the model {@code llm4s.rerank.cohere.model} names, or Cohere's default. The key is
   * read when the pipeline is built, from {@code llm4s.rerank.cohere.apiKey}, else {@code COHERE_API_KEY}; without
   * one, {@code build()} is a failed result of kind {@code CONFIGURATION}.
   */
  public static JRagReranker cohere() {
    return new JRagReranker(Kind.COHERE, null, null);
  }

  /** Cohere's reranking API, as {@link #cohere()}, with {@code model} (such as {@code rerank-english-v3.0}). */
  public static JRagReranker cohere(String model) {
    return new JRagReranker(Kind.COHERE, model, null);
  }

  /** This reranker given {@code candidates} chunks to order, at least 1; never fewer than {@code topK}. */
  public JRagReranker candidates(int candidates) {
    return new JRagReranker(kind, model, candidates);
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof JRagReranker that
        && kind == that.kind
        && Objects.equals(model, that.model)
        && Objects.equals(candidates, that.candidates);
  }

  @Override
  public int hashCode() {
    return Objects.hash(kind, model, candidates);
  }

  @Override
  public String toString() {
    return "JRagReranker("
        + kind.name().toLowerCase(java.util.Locale.ROOT)
        + (model == null ? "" : " " + model)
        + (candidates == null ? "" : ", " + candidates + " candidates")
        + ")";
  }
}
