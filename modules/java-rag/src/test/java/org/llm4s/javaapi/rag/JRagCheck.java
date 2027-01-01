package org.llm4s.javaapi.rag;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.llm4s.javaapi.JEmbeddingClient;
import org.llm4s.javaapi.JLlmClient;
import org.llm4s.javaapi.LlmException;
import org.llm4s.javaapi.LlmResult;

/**
 * {@link JRag} and its builder, answer and sources from real Java source, compiled by sbt with javac against the
 * module's public API and driven by {@code JRagSpec}. Nothing here names a Scala type.
 */
final class JRagCheck {

  private JRagCheck() {}

  /** The query-transformer builder methods from Java. */
  static JRagBuilder queryTransformer(JRagBuilder builder) {
    return builder.queryTransformer("append dog", query -> query + " dog");
  }

  static JRagBuilder llmQueryRewriter(JRagBuilder builder, JLlmClient client) {
    return builder.llmQueryRewriter(client);
  }

  /**
   * Ingests two documents, asks a question one of them answers and reads the answer back: its text, then each source
   * as {@code documentId|content}, best first, then the usage the model reported.
   */
  static List<String> ingestTwoAndAsk(JEmbeddingClient embeddings, JLlmClient llm, String question) {
    List<String> log = new ArrayList<>();
    try (JRag rag = JRag.builder().embeddings(embeddings).llm(llm).store(JRag.inMemory()).build().get()) {
      int cats = rag.ingestText("The cat sat on the mat.", "cats").get();
      int dogs = rag.ingestText("The dog chewed a bone.", "dogs", Map.of("topic", "dogs")).get();
      log.add("chunks:" + cats + "+" + dogs + " documents:" + rag.documentCount() + " total:" + rag.chunkCount());

      JRagAnswer answer = rag.ask(question).get();
      log.add("question:" + answer.question());
      log.add("answer:" + answer.answer());
      for (JRagSource source : answer.sources()) {
        log.add("source:" + source.documentId() + "|" + source.content());
      }
      answer.usage().ifPresent(u -> log.add("usage:" + u.promptTokens() + "/" + u.completionTokens()));
      log.add("top1:" + documentIds(rag.ask(question, 1).get().sources()));
    }
    return log;
  }

  /** {@code search}, with the builder's {@code topK} and with one given, as {@code documentId} lists. */
  static List<String> search(JEmbeddingClient embeddings, String query) {
    List<String> log = new ArrayList<>();
    try (JRag rag = JRag.builder().embeddings(embeddings).topK(2).build().get()) {
      rag.ingestText("The cat sat on the mat.", "cats").get();
      rag.ingestText("The dog chewed a bone.", "dogs").get();
      rag.ingestText("Scala runs on the JVM.", "scala").get();
      log.add("default:" + documentIds(rag.search(query).get()));
      log.add("top1:" + documentIds(rag.search(query, 1).get()));
    }
    return log;
  }

  /** Every file of a directory, ingested in one call, and the sources a question finds in them. */
  static List<String> ingestDirectory(JEmbeddingClient embeddings, JLlmClient llm, Path dir, String question) {
    List<String> log = new ArrayList<>();
    try (JRag rag = JRag.builder().embeddings(embeddings).llm(llm).chunking(200, 20).build().get()) {
      log.add("chunks:" + rag.ingest(dir, Map.of("team", "docs")).get());
      for (JRagSource source : rag.ask(question).get().sources()) {
        Map<String, String> metadata = source.metadata();
        log.add(source.documentId() + "|" + metadata.get("source") + "|" + metadata.get("team") + "|"
            + metadata.get("path").endsWith(source.documentId()));
      }
    }
    return log;
  }

  /** What a pipeline with nothing indexed answers, and finds. */
  static List<String> empty(JEmbeddingClient embeddings, JLlmClient llm) {
    List<String> log = new ArrayList<>();
    try (JRag rag = JRag.builder().embeddings(embeddings).llm(llm).build().get()) {
      JRagAnswer answer = rag.ask("Where did the cat sit?").get();
      log.add("answer:" + answer.answer());
      log.add("sources:" + answer.sources().size());
      log.add("search:" + rag.search("cat").get().size());
      log.add("documents:" + rag.documentCount() + " chunks:" + rag.chunkCount());
    }
    return log;
  }

  /** A pipeline in SQLite, closed and opened again over the same file: what was ingested is still found. */
  static List<String> sqlite(JEmbeddingClient embeddings, Path file) {
    List<String> log = new ArrayList<>();
    JRagStore store = JRag.sqlite(file);
    log.add("store:" + store.isInMemory() + ":" + store.file().map(Path::getFileName).orElseThrow());
    try (JRag first = JRag.builder().embeddings(embeddings).store(store).build().get()) {
      log.add("ingested:" + first.ingestText("The cat sat on the mat.", "cats").get());
    }
    try (JRag second = JRag.builder().embeddings(embeddings).store(store).build().get()) {
      log.add("found:" + documentIds(second.search("cat").get()));
    }
    return log;
  }

  /**
   * Query options from Java (#3022): a metadata filter, a minimum score, a {@code topK} and a no-context answer, on
   * {@code search} and {@code ask}; each logged as {@code documentId} lists or the answer.
   */
  static List<String> queryOptions(JEmbeddingClient embeddings, JLlmClient llm) {
    List<String> log = new ArrayList<>();
    try (JRag rag = JRag.builder().embeddings(embeddings).llm(llm).fusion(JRagFusion.vectorOnly()).build().get()) {
      rag.ingestText("The cat sat on the mat.", "cats", Map.of("kind", "pet", "lang", "en")).get();
      rag.ingestText("The dog sat on the rug.", "dogs", Map.of("kind", "pet", "lang", "de")).get();
      rag.ingestText("Scala runs on the JVM.", "scala", Map.of("kind", "code", "lang", "en")).get();

      JRagFilter pets = JRagFilter.equalTo("kind", "pet");
      log.add("pets:" + documentIds(rag.search("sat", JRagQueryOptions.defaults().filter(pets)).get()));
      JRagFilter englishPets = pets.and(JRagFilter.in("lang", List.of("en")));
      log.add("english pets:" + documentIds(rag.search("sat", JRagQueryOptions.defaults().filter(englishPets)).get()));
      log.add(
          "not pets:"
              + documentIds(rag.search("sat", JRagQueryOptions.defaults().filter(pets.negate())).get()));
      log.add(
          "top1:" + documentIds(rag.search("cat sat", JRagQueryOptions.defaults().topK(1)).get()));
      log.add(
          "close only:"
              + documentIds(rag.search("cat mat", JRagQueryOptions.defaults().minScore(0.9)).get()));

      JRagAnswer none =
          rag.ask(
                  "Where did the cat sit?",
                  JRagQueryOptions.defaults().filter(JRagFilter.hasKey("absent")).noContextAnswer("No idea."))
              .get();
      log.add("none:" + none.answer() + " sources:" + none.sources().size() + " usage:" + none.usage().isPresent());
      log.add("invalid:" + rag.search("cat", JRagQueryOptions.defaults().minScore(2.0)).getError().getKind());
      log.add("null:" + rag.search("cat", (JRagQueryOptions) null).getError().getKind());
    }
    return log;
  }

  /**
   * The builder's chunking, fusion and reranker options (#3021), each built into a pipeline that searches; the LLM
   * reranker asks {@code scorer}, a model that answers with scores.
   */
  static List<String> builderOptions(JEmbeddingClient embeddings, JLlmClient llm, JLlmClient scorer) {
    List<String> log = new ArrayList<>();
    JRagBuilder base = JRag.builder().embeddings(embeddings).llm(llm);
    List<JRagBuilder> builders =
        List.of(
            base.chunking(JRagChunking.SIMPLE, 10, 0),
            base.chunking(JRagChunking.MARKDOWN, 200, 20),
            base.fusion(JRagFusion.rrf(10)),
            base.fusion(JRagFusion.rrf(0)),
            base.fusion(JRagFusion.weighted(0.7, 0.3)),
            base.fusion(JRagFusion.keywordOnly()),
            base.llm(scorer).reranker(JRagReranker.llm().candidates(5)),
            base.reranker(JRagReranker.none()));
    for (JRagBuilder builder : builders) {
      try (JRag rag = builder.build().get()) {
        int chunks = rag.ingestText("The cat sat on the mat.", "cats").get();
        log.add(chunks + ":" + documentIds(rag.search("cat").get()));
      }
    }
    log.add("bad weights:" + base.fusion(JRagFusion.weighted(-1, 0)).build().getError().getKind());
    log.add("bad k:" + base.fusion(JRagFusion.rrf(-1)).build().getError().getKind());
    log.add("bad candidates:" + base.reranker(JRagReranker.llm().candidates(0)).build().getError().getKind());
    log.add("no strategy:" + base.chunking(null, 100, 10).build().getError().getKind());
    log.add(
        "llm reranker without llm:"
            + JRag.builder().embeddings(embeddings).reranker(JRagReranker.llm()).build().getError().getKind());
    return log;
  }

  /**
   * {@code sync} over a directory (#3021), with a SQLite store opened again between syncs: the second sync finds the
   * first's documents unchanged, then picks up an edit, a new file and a deleted one.
   */
  static List<String> sync(JEmbeddingClient embeddings, Path dir, Path store) throws java.io.IOException {
    List<String> log = new ArrayList<>();
    java.nio.file.Files.writeString(dir.resolve("cats.txt"), "The cat sat on the mat.");
    java.nio.file.Files.writeString(dir.resolve("dogs.txt"), "The dog chewed a bone.");
    try (JRag first = JRag.builder().embeddings(embeddings).store(JRag.sqlite(store)).build().get()) {
      log.add("first:" + describe(first.sync(dir).get()));
    }
    try (JRag second = JRag.builder().embeddings(embeddings).store(JRag.sqlite(store)).build().get()) {
      log.add("reopened:" + second.documentCount() + "/" + second.chunkCount() + "/" + second.storedChunkCount().get());
      log.add("again:" + describe(second.sync(dir).get()));
      java.nio.file.Files.writeString(dir.resolve("cats.txt"), "The cat slept on the sofa.");
      java.nio.file.Files.delete(dir.resolve("dogs.txt"));
      java.nio.file.Files.writeString(dir.resolve("birds.txt"), "The bird sang in the tree.");
      log.add("changed:" + describe(second.sync(dir).get()));
      log.add("documents:" + second.documentCount());
      log.add("missing:" + second.sync(dir.resolve("absent")).getError().getKind());
      log.add("blank source:" + second.sync(dir, " ").getError().getKind());
    }
    return log;
  }

  private static String describe(JRagSyncStats stats) {
    return stats.added()
        + " added, "
        + stats.updated()
        + " updated, "
        + stats.deleted()
        + " deleted, "
        + stats.unchanged()
        + " unchanged, "
        + stats.failures().size()
        + " failed";
  }

  /** Each call, read as a Java caller reads a failure: its kind and message, nothing thrown. */
  static List<String> failures(JRag rag) {
    List<String> log = new ArrayList<>();
    log.add("ingest:" + describe(rag.ingestText("The cat sat on the mat.", "cats")));
    log.add("ask:" + describe(rag.ask("Where did the cat sit?")));
    log.add("search:" + describe(rag.search("cat")));
    return log;
  }

  /** A {@code switch} on the failure's kind, as the guide shows it. */
  static String react(LlmResult<JRagAnswer> result) {
    if (result.isSuccess()) {
      return "answered";
    }
    LlmException error = result.getError();
    return switch (error.getKind()) {
      case AUTHENTICATION, CONFIGURATION -> "fix the setup: " + error.getMessage();
      case RATE_LIMIT -> "wait and retry";
      default -> "failed: " + error.getKind();
    };
  }

  /** Every argument a builder or a pipeline refuses, as {@code kind:message}. */
  static List<String> invalidArguments(JEmbeddingClient embeddings) {
    List<String> log = new ArrayList<>();
    JRagBuilder builder = JRag.builder().embeddings(embeddings);
    for (LlmResult<JRag> built : List.of(
        JRag.builder().build(),
        builder.embeddings(null).build(),
        builder.store(null).build(),
        builder.store(JRag.sqlite(null)).build(),
        builder.chunking(0, 0).build(),
        builder.chunking(100, 100).build(),
        builder.chunking(100, -1).build(),
        builder.topK(0).build())) {
      log.add("build " + describe(built));
    }

    Map<String, String> nullValue = new HashMap<>();
    nullValue.put("topic", null);
    Map<String, String> nullKey = new HashMap<>();
    nullKey.put(null, "x");
    try (JRag rag = builder.build().get()) {
      log.add("ingestText " + describe(rag.ingestText(null, "id")));
      log.add("ingestText " + describe(rag.ingestText("text", null)));
      log.add("ingestText " + describe(rag.ingestText("text", "  ")));
      log.add("ingestText " + describe(rag.ingestText("text", "id", null)));
      log.add("ingestText " + describe(rag.ingestText("text", "id", nullValue)));
      log.add("ingestText " + describe(rag.ingestText("text", "id", nullKey)));
      log.add("ingest " + describe(rag.ingest(null)));
      log.add("ingest " + describe(rag.ingest(Path.of("no", "such", "file.txt"))));
      log.add("ask " + describe(rag.ask(null)));
      log.add("ask " + describe(rag.ask(" ")));
      log.add("ask " + describe(rag.ask("question", 0)));
      log.add("search " + describe(rag.search(null)));
      log.add("search " + describe(rag.search("query", 0)));
      log.add("ask without llm " + describe(rag.ask("question")));
      log.add("documents:" + rag.documentCount());
    }
    return log;
  }

  /** {@code askStream} with a lambda listener: each piece into {@code pieces}, no other callback. */
  static JRagAnswerStream streamPieces(JRag rag, String question, List<String> pieces) {
    return rag.askStream(question, pieces::add).get();
  }

  private static List<String> documentIds(List<JRagSource> sources) {
    List<String> ids = new ArrayList<>();
    for (JRagSource source : sources) {
      ids.add(source.documentId());
    }
    return ids;
  }

  private static String describe(LlmResult<?> result) {
    if (result.isSuccess()) {
      return "ok:" + result.get();
    }
    LlmException error = result.getError();
    return error.getKind() + ":" + error.getMessage();
  }
}
