package org.llm4s.javaapi.rag;

import java.util.Objects;
import java.util.Optional;
import org.llm4s.javaapi.LlmException;

/**
 * A document a {@link JRag#sync(java.nio.file.Path)} could not bring up to date, and why: its read, ingest or delete
 * failed (#3021). It keeps what was indexed before; the next sync tries it again.
 *
 * <p>A value: two are equal when their document ids, error kinds and messages are. Not {@code Serializable}. Built
 * only by this package.
 */
public final class JRagSyncFailure {

  private final String documentId;
  private final LlmException error;

  JRagSyncFailure(String documentId, LlmException error) {
    this.documentId = documentId;
    this.error = error;
  }

  /** The document's id; empty for a failure that names no document, such as a failed read of the sync's registry. */
  public Optional<String> documentId() {
    return Optional.ofNullable(documentId);
  }

  /** Why it failed: {@code getKind()} says which kind of failure, as for any failed result. */
  public LlmException error() {
    return error;
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof JRagSyncFailure that
        && Objects.equals(documentId, that.documentId)
        && error.getKind() == that.error.getKind()
        && Objects.equals(error.getMessage(), that.error.getMessage());
  }

  @Override
  public int hashCode() {
    return Objects.hash(documentId, error.getKind(), error.getMessage());
  }

  @Override
  public String toString() {
    return "JRagSyncFailure(" + (documentId == null ? "no document" : documentId) + ": " + error.getMessage() + ")";
  }
}
