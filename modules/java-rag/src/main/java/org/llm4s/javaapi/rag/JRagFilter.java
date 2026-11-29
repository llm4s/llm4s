package org.llm4s.javaapi.rag;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;

/**
 * A condition on a chunk's metadata, for {@link JRagQueryOptions#filter(JRagFilter)} (#3022): a search returns only
 * the chunks that match it, and an answer is given only from them. The metadata is what {@code ingest} and
 * {@code ingestText} were given, plus what the pipeline adds - {@code docId}, {@code chunkIndex}, and for a file
 * {@code source} and {@code path}.
 *
 * <pre>{@code
 * JRagFilter english = JRagFilter.equalTo("lang", "en");
 * JRagFilter handbook = JRagFilter.in("source", List.of("handbook.md", "faq.md"));
 * rag.search("refunds", JRagQueryOptions.defaults().filter(english.and(handbook)));
 * }</pre>
 *
 * <p>A value: two are equal when they are the same condition. Not {@code Serializable}. Built only by its factories,
 * which never throw: a {@code null} key, value or filter makes the search a failed result of kind
 * {@code VALIDATION}.
 */
public final class JRagFilter {

  enum Kind {
    EQUALS,
    CONTAINS,
    HAS_KEY,
    IN,
    AND,
    OR,
    NOT
  }

  final Kind kind;
  final String key;
  final String value;
  final Set<String> values;
  final JRagFilter left;
  final JRagFilter right;

  private JRagFilter(Kind kind, String key, String value, Set<String> values, JRagFilter left, JRagFilter right) {
    this.kind = kind;
    this.key = key;
    this.value = value;
    this.values = values;
    this.left = left;
    this.right = right;
  }

  /** Chunks whose {@code key} is {@code value}. */
  public static JRagFilter equalTo(String key, String value) {
    return new JRagFilter(Kind.EQUALS, key, value, null, null, null);
  }

  /** Chunks whose {@code key} contains {@code substring}. */
  public static JRagFilter contains(String key, String substring) {
    return new JRagFilter(Kind.CONTAINS, key, substring, null, null, null);
  }

  /** Chunks that have {@code key}, with any value. */
  public static JRagFilter hasKey(String key) {
    return new JRagFilter(Kind.HAS_KEY, key, null, null, null, null);
  }

  /** Chunks whose {@code key} is one of {@code values}; copied, so changing the collection later changes nothing. */
  public static JRagFilter in(String key, Collection<String> values) {
    Set<String> copy = values == null ? null : Collections.unmodifiableSet(new LinkedHashSet<>(values));
    return new JRagFilter(Kind.IN, key, null, copy, null, null);
  }

  /** Chunks that match {@code filter} and this. */
  public JRagFilter and(JRagFilter filter) {
    return new JRagFilter(Kind.AND, null, null, null, this, filter);
  }

  /** Chunks that match {@code filter} or this. */
  public JRagFilter or(JRagFilter filter) {
    return new JRagFilter(Kind.OR, null, null, null, this, filter);
  }

  /** Chunks that do not match this. */
  public JRagFilter negate() {
    return new JRagFilter(Kind.NOT, null, null, null, this, null);
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof JRagFilter that
        && kind == that.kind
        && Objects.equals(key, that.key)
        && Objects.equals(value, that.value)
        && Objects.equals(values, that.values)
        && Objects.equals(left, that.left)
        && Objects.equals(right, that.right);
  }

  @Override
  public int hashCode() {
    return Objects.hash(kind, key, value, values, left, right);
  }

  @Override
  public String toString() {
    return switch (kind) {
      case EQUALS -> key + " = " + value;
      case CONTAINS -> key + " contains " + value;
      case HAS_KEY -> "has " + key;
      case IN -> key + " in " + values;
      case AND -> "(" + left + " and " + right + ")";
      case OR -> "(" + left + " or " + right + ")";
      case NOT -> "not " + left;
    };
  }
}
