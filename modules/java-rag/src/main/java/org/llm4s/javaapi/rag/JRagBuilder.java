package org.llm4s.javaapi.rag;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;
import java.util.function.Function;
import org.llm4s.error.LLMError;
import org.llm4s.javaapi.JCompletionOptions;
import org.llm4s.javaapi.JEmbeddingClient;
import org.llm4s.javaapi.JLlmClient;
import org.llm4s.javaapi.JMessage;
import org.llm4s.javaapi.LlmResult;
import org.llm4s.rag.QuestionCondenser;
import org.llm4s.rag.transform.QueryTransformer;
import scala.util.Either;

/**
 * Builds a {@link JRag}: start with {@link JRag#builder()}, give it an embedding client - and a chat client, to
 * {@code ask} - and {@link #build()} it.
 *
 * <pre>{@code
 * JRag rag = JRag.builder()
 *     .embeddings(Llm4s.createDefaultEmbeddingClient().get())
 *     .llm(Llm4s.createDefaultClient().get())
 *     .store(JRag.inMemory())
 *     .chunking(800, 150)
 *     .build()
 *     .get();
 * }</pre>
 *
 * <p>{@code embeddings} is required; everything else has the default {@code llm4s-rag} gives it. Immutable: every
 * method returns a new builder, so one can be shared, and forked into several pipelines. A setter never throws: a
 * value that is missing or out of range makes {@link #build()} return a failed result of kind {@code VALIDATION} that
 * names the field.
 */
public final class JRagBuilder {

  static final JRagBuilder EMPTY =
      new JRagBuilder(null, null, JRagStore.inMemory(), null, null, null, null, null, null, null, null, null, List.of());

  private final JEmbeddingClient embeddings;
  private final JLlmClient llm;
  private final JRagStore store;
  private final Integer chunkSize;
  private final Integer chunkOverlap;
  private final Integer topK;
  private final String systemPrompt;
  private final JCompletionOptions completionOptions;
  private final QuestionCondenser questionCondenser;
  private final JRagChunking chunkingStrategy;
  private final JRagFusion fusion;
  private final JRagReranker reranker;
  private final List<Either<LLMError, QueryTransformer>> queryTransformers;

  private JRagBuilder(
      JEmbeddingClient embeddings,
      JLlmClient llm,
      JRagStore store,
      Integer chunkSize,
      Integer chunkOverlap,
      Integer topK,
      String systemPrompt,
      JCompletionOptions completionOptions,
      QuestionCondenser questionCondenser,
      JRagChunking chunkingStrategy,
      JRagFusion fusion,
      JRagReranker reranker,
      List<Either<LLMError, QueryTransformer>> queryTransformers) {
    this.embeddings = embeddings;
    this.llm = llm;
    this.store = store;
    this.chunkSize = chunkSize;
    this.chunkOverlap = chunkOverlap;
    this.topK = topK;
    this.systemPrompt = systemPrompt;
    this.completionOptions = completionOptions;
    this.questionCondenser = questionCondenser;
    this.chunkingStrategy = chunkingStrategy;
    this.fusion = fusion;
    this.reranker = reranker;
    this.queryTransformers = queryTransformers;
  }

  /**
   * The client that embeds the chunks ingested and the questions asked - required. Every chunk is embedded as a
   * document and every question as a query, with the client's model.
   */
  public JRagBuilder embeddings(JEmbeddingClient embeddings) {
    return new JRagBuilder(
        embeddings,
        llm,
        store,
        chunkSize,
        chunkOverlap,
        topK,
        systemPrompt,
        completionOptions,
        questionCondenser,
        chunkingStrategy,
        fusion,
        reranker,
        queryTransformers);
  }

  /**
   * The chat client that answers a question from the chunks found for it; without one, {@code ask} is a failed result
   * of kind {@code CONFIGURATION} and only {@code search} works. {@code null} for none.
   */
  public JRagBuilder llm(JLlmClient llm) {
    return new JRagBuilder(
        embeddings,
        llm,
        store,
        chunkSize,
        chunkOverlap,
        topK,
        systemPrompt,
        completionOptions,
        questionCondenser,
        chunkingStrategy,
        fusion,
        reranker,
        queryTransformers);
  }

  /** Where the chunks are kept: {@link JRag#inMemory()}, the default, or {@link JRag#sqlite(java.nio.file.Path)}. */
  public JRagBuilder store(JRagStore store) {
    return new JRagBuilder(
        embeddings,
        llm,
        store,
        chunkSize,
        chunkOverlap,
        topK,
        systemPrompt,
        completionOptions,
        questionCondenser,
        chunkingStrategy,
        fusion,
        reranker,
        queryTransformers);
  }

  /**
   * How documents are split: chunks of about {@code size} characters, at least 1, each repeating the last
   * {@code overlap} characters of the one before, at least 0 and less than {@code size}. Chunks end at a sentence
   * where they can. The default is 800 and 150.
   */
  public JRagBuilder chunking(int size, int overlap) {
    return new JRagBuilder(
        embeddings,
        llm,
        store,
        size,
        overlap,
        topK,
        systemPrompt,
        completionOptions,
        questionCondenser,
        JRagChunking.SENTENCE,
        fusion,
        reranker,
        queryTransformers);
  }

  /**
   * How documents are split (#3021): by {@code strategy}, in chunks of about {@code size} characters, at least 1,
   * each repeating the last {@code overlap} characters of the one before, at least 0 and less than {@code size}.
   * {@code chunking(size, overlap)} is {@code chunking(JRagChunking.SENTENCE, size, overlap)}. A {@code null}
   * strategy makes {@link #build()} a failed result of kind {@code VALIDATION}.
   */
  public JRagBuilder chunking(JRagChunking strategy, int size, int overlap) {
    return new JRagBuilder(
        embeddings,
        llm,
        store,
        size,
        overlap,
        topK,
        systemPrompt,
        completionOptions,
        questionCondenser,
        strategy,
        fusion,
        reranker,
        queryTransformers);
  }

  /**
   * How a question's chunks are searched for (#3021): {@link JRagFusion#rrf()}, the default, fuses the vector and the
   * keyword search by rank; {@link JRagFusion#weighted(double, double)} by score; {@link JRagFusion#vectorOnly()} and
   * {@link JRagFusion#keywordOnly()} run one search. {@code null} for the default.
   */
  public JRagBuilder fusion(JRagFusion fusion) {
    return new JRagBuilder(
        embeddings,
        llm,
        store,
        chunkSize,
        chunkOverlap,
        topK,
        systemPrompt,
        completionOptions,
        questionCondenser,
        chunkingStrategy,
        fusion,
        reranker,
        queryTransformers);
  }

  /**
   * Reorder the chunks a search found before answering from them (#3021): {@link JRagReranker#llm()} with the chat
   * client, or {@link JRagReranker#cohere()}. {@code null} or {@link JRagReranker#none()} for none, the default.
   */
  public JRagBuilder reranker(JRagReranker reranker) {
    return new JRagBuilder(
        embeddings,
        llm,
        store,
        chunkSize,
        chunkOverlap,
        topK,
        systemPrompt,
        completionOptions,
        questionCondenser,
        chunkingStrategy,
        fusion,
        reranker,
        queryTransformers);
  }

  /** How many chunks a search returns, and a question is answered from, at least 1. The default is 5. */
  public JRagBuilder topK(int topK) {
    return new JRagBuilder(
        embeddings,
        llm,
        store,
        chunkSize,
        chunkOverlap,
        topK,
        systemPrompt,
        completionOptions,
        questionCondenser,
        chunkingStrategy,
        fusion,
        reranker,
        queryTransformers);
  }

  /**
   * The instructions the model is given with the chunks, instead of the default, which tells it to answer from them
   * alone and to say when they are not enough. {@code null} for the default.
   */
  public JRagBuilder systemPrompt(String systemPrompt) {
    return new JRagBuilder(
        embeddings,
        llm,
        store,
        chunkSize,
        chunkOverlap,
        topK,
        systemPrompt,
        completionOptions,
        questionCondenser,
        chunkingStrategy,
        fusion,
        reranker,
        queryTransformers);
  }

  /**
   * The options the model answers with (temperature, max tokens, reasoning and the rest), instead of the default,
   * temperature 0.0, so the answer keeps to the chunks. {@code null} for the default.
   *
   * <pre>{@code
   * builder.completionOptions(JCompletionOptions.builder().temperature(0.3).maxTokens(512).build())
   * }</pre>
   */
  public JRagBuilder completionOptions(JCompletionOptions completionOptions) {
    return new JRagBuilder(
        embeddings,
        llm,
        store,
        chunkSize,
        chunkOverlap,
        topK,
        systemPrompt,
        completionOptions,
        questionCondenser,
        chunkingStrategy,
        fusion,
        reranker,
        queryTransformers);
  }

  /**
   * Condense a chat's follow-up into a standalone question to search with, by asking {@code client} (#2766): with a
   * history passed to {@code ask} or {@code askStream}, "how much is the second one?" is searched for as what it
   * refers to, while the model answers the question asked. It is {@code llm4s-rag}'s built-in condenser: one call to
   * {@code client} at temperature 0 with the latest 10 user and assistant messages. A failed call fails the
   * {@code ask} with that failure's kind; a blank reply searches with the question asked. A small, fast model is
   * usually enough. {@code null} for none, the default, which searches with the question asked. Replaces a condenser
   * set with {@link #questionCondenser(BiFunction)}.
   */
  public JRagBuilder llmQuestionCondenser(JLlmClient client) {
    return withCondenser(RagBuilds.llmCondenser(client));
  }

  /**
   * Condense a chat's follow-up into the standalone question to search with, by a function of the question and the
   * history, oldest first, called only when the history is not empty. A {@code null} or blank return searches with the
   * question asked; an exception fails the {@code ask} (kind {@code OTHER}). {@code null} for none. Replaces a
   * condenser set with {@link #llmQuestionCondenser(JLlmClient)}.
   *
   * <pre>{@code
   * builder.questionCondenser((question, history) -> question + " " + history.get(history.size() - 1).content())
   * }</pre>
   */
  public JRagBuilder questionCondenser(BiFunction<String, List<JMessage>, String> condenser) {
    return withCondenser(RagBuilds.condenser(condenser));
  }

  private JRagBuilder withCondenser(QuestionCondenser condenser) {
    return new JRagBuilder(
        embeddings,
        llm,
        store,
        chunkSize,
        chunkOverlap,
        topK,
        systemPrompt,
        completionOptions,
        condenser,
        chunkingStrategy,
        fusion,
        reranker,
        queryTransformers);
  }

  /**
   * Append a named query transformer. Transformers run in the order they were added, before a search embeds its
   * query. A {@code null} or blank return keeps the query the function was given; an exception fails the search or
   * ask (kind {@code OTHER}). A {@code null} name or function makes {@link #build()} fail with kind
   * {@code VALIDATION}.
   */
  public JRagBuilder queryTransformer(String name, Function<String, String> transform) {
    return withTransformer(RagBuilds.transformer(name, transform));
  }

  /**
   * Append the built-in LLM query rewriter over {@code client}, which asks the model to make the query more
   * specific before searching. A {@code null} client makes {@link #build()} fail with kind {@code VALIDATION}.
   */
  public JRagBuilder llmQueryRewriter(JLlmClient client) {
    return withTransformer(RagBuilds.llmQueryRewriter(client));
  }

  private JRagBuilder withTransformer(Either<LLMError, QueryTransformer> transformer) {
    var transformers = new ArrayList<>(queryTransformers);
    transformers.add(transformer);
    return new JRagBuilder(
        embeddings,
        llm,
        store,
        chunkSize,
        chunkOverlap,
        topK,
        systemPrompt,
        completionOptions,
        questionCondenser,
        chunkingStrategy,
        fusion,
        reranker,
        List.copyOf(transformers));
  }

  /**
   * The pipeline, or why there is none: a missing embedding client or store, or a value out of range, is a failed
   * result of kind {@code VALIDATION} naming the field; a SQLite store that cannot be opened is a failed result too.
   * Sends no request and never throws.
   */
  public LlmResult<JRag> build() {
    return RagBuilds.build(
        embeddings,
        llm,
        store,
        chunkingStrategy,
        chunkSize,
        chunkOverlap,
        topK,
        systemPrompt,
        completionOptions,
        questionCondenser,
        fusion,
        reranker,
        queryTransformers);
  }

  /** The fields set so far. */
  @Override
  public String toString() {
    return "JRagBuilder(embeddings="
        + embeddings
        + ", llm="
        + (llm == null ? "none" : "set")
        + ", store="
        + store
        + ", chunking="
        + (chunkSize == null ? "default" : chunkingStrategy + " " + chunkSize + "/" + chunkOverlap)
        + ", topK="
        + (topK == null ? "default" : topK)
        + ", systemPrompt="
        + (systemPrompt == null ? "default" : "set")
        + ", completionOptions="
        + (completionOptions == null ? "default" : completionOptions)
        + ", queryTransformers="
        + queryTransformers.size()
        + ", questionCondenser="
        + (questionCondenser == null ? "none" : "set")
        + ", fusion="
        + (fusion == null ? "default" : fusion)
        + ", reranker="
        + (reranker == null ? "none" : reranker)
        + ")";
  }
}
