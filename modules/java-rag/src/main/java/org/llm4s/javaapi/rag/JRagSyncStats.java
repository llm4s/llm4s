package org.llm4s.javaapi.rag;

import java.util.List;
import java.util.Objects;

/**
 * What one {@link JRag#sync(java.nio.file.Path)} did (#3021): the documents it added, updated, deleted and found
 * unchanged, and the ones it could not bring up to date. A sync with failures still succeeds, with what it did.
 *
 * <p>A value: two are equal when every field is. Not {@code Serializable}. Built only by this package - its
 * constructor is package-private, so fields can be added without breaking a caller.
 */
public final class JRagSyncStats {

  private final int added;
  private final int updated;
  private final int deleted;
  private final int unchanged;
  private final List<JRagSyncFailure> failures;

  /** {@code failures} is the package's own unmodifiable copy. */
  JRagSyncStats(int added, int updated, int deleted, int unchanged, List<JRagSyncFailure> failures) {
    this.added = added;
    this.updated = updated;
    this.deleted = deleted;
    this.unchanged = unchanged;
    this.failures = failures;
  }

  /** Documents the source has that the store did not: ingested. */
  public int added() {
    return added;
  }

  /** Documents whose content changed since they were last synced: ingested again, replacing their chunks. */
  public int updated() {
    return updated;
  }

  /** Documents the store had that the source no longer has: deleted. */
  public int deleted() {
    return deleted;
  }

  /** Documents whose content had not changed: left as they were, not embedded again. */
  public int unchanged() {
    return unchanged;
  }

  /** The documents the sync could not bring up to date, and why; each keeps what was indexed before. Unmodifiable. */
  public List<JRagSyncFailure> failures() {
    return failures;
  }

  /** Whether anything failed. */
  public boolean hasFailures() {
    return !failures.isEmpty();
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof JRagSyncStats that
        && added == that.added
        && updated == that.updated
        && deleted == that.deleted
        && unchanged == that.unchanged
        && failures.equals(that.failures);
  }

  @Override
  public int hashCode() {
    return Objects.hash(added, updated, deleted, unchanged, failures);
  }

  @Override
  public String toString() {
    return "JRagSyncStats(added="
        + added
        + ", updated="
        + updated
        + ", deleted="
        + deleted
        + ", unchanged="
        + unchanged
        + ", failures="
        + failures.size()
        + ")";
  }
}
