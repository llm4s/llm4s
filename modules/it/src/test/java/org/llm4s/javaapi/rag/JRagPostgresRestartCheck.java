package org.llm4s.javaapi.rag;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.llm4s.javaapi.JEmbeddingClient;

/**
 * A {@link JRag} on PostgreSQL from real Java source, driven by {@code JRagPostgresIntegrationSpec}. Nothing here names
 * a Scala type.
 */
final class JRagPostgresRestartCheck {

  private JRagPostgresRestartCheck() {}

  /**
   * Syncs two files into {@code first}, closes it, and opens {@code second}, the same tables again, as a restarted
   * application does: what is there, what each search finds, and what a sync does before and after the files change.
   */
  static List<String> restart(JEmbeddingClient embeddings, JRagStore first, JRagStore second, Path dir)
      throws IOException {
    List<String> log = new ArrayList<>();
    Files.writeString(dir.resolve("cats.txt"), "The cat sat on the mat.");
    Files.writeString(dir.resolve("dogs.txt"), "The dog chewed a bone.");
    try (JRag rag = JRag.builder().embeddings(embeddings).store(first).build().get()) {
      log.add("first:" + describe(rag.sync(dir).get()));
    }
    JRagBuilder reopened = JRag.builder().embeddings(embeddings).store(second).topK(1);
    try (JRag words = reopened.fusion(JRagFusion.keywordOnly()).build().get()) {
      log.add("keywords:" + names(words.search("chewed").get()));
    }
    try (JRag rag = reopened.build().get()) {
      log.add("reopened:" + rag.documentCount() + "/" + rag.chunkCount() + "/" + rag.storedChunkCount().get());
      log.add("vectors:" + names(rag.search("cat").get()));
      log.add("again:" + describe(rag.sync(dir).get()));

      Files.writeString(dir.resolve("cats.txt"), "The cat slept in the garden.");
      Files.delete(dir.resolve("dogs.txt"));
      Files.writeString(dir.resolve("birds.txt"), "The bird sang in the tree.");
      log.add("changed:" + describe(rag.sync(dir).get()));
      log.add("garden:" + names(rag.search("garden").get()));

      rag.clear().get();
      log.add("cleared:" + rag.documentCount() + "/" + rag.storedChunkCount().get());
      log.add("after clear:" + describe(rag.sync(dir).get()));
    }
    return log;
  }

  private static List<String> names(List<JRagSource> sources) {
    return sources.stream().map(s -> Path.of(s.documentId()).getFileName().toString()).toList();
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
}
