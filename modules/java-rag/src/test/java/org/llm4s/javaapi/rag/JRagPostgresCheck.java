package org.llm4s.javaapi.rag;

import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.llm4s.javaapi.JEmbeddingClient;
import org.llm4s.javaapi.LlmResult;

/** {@link JRag#postgres} from real Java source, driven by {@code JRagPostgresSpec}. Nothing here names a Scala type. */
final class JRagPostgresCheck {

  private JRagPostgresCheck() {}

  static LlmResult<JRag> build(JEmbeddingClient embeddings, JRagStore store) {
    return JRag.builder().embeddings(embeddings).store(store).build();
  }

  /** Every PostgreSQL store a builder refuses, as {@code kind:message}. */
  static List<String> invalidStores(JEmbeddingClient embeddings, String url, DataSource pool) {
    List<String> log = new ArrayList<>();
    for (JRagStore store : List.of(
        JRag.postgres(null, "user", "pw", "docs"),
        JRag.postgres(" ", "user", "pw", "docs"),
        JRag.postgres(url, null, "pw", "docs"),
        JRag.postgres(url, "user", null, "docs"),
        JRag.postgres(url, "user", "pw", null),
        JRag.postgres(null, "docs"),
        JRag.postgres(pool, null),
        JRag.postgres(pool, "docs; DROP TABLE users"))) {
      LlmResult<JRag> built = build(embeddings, store);
      log.add(built.getError().getKind() + ":" + built.getError().getMessage());
    }
    return log;
  }
}
