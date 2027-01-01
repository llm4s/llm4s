package org.llm4s.javaapi.rag;

import java.nio.file.Path;
import java.util.Optional;
import javax.sql.DataSource;
import org.llm4s.security.Secret;

/**
 * Where a {@link JRag} keeps its chunks, their vectors and its keyword index: in memory, in SQLite files, or in a
 * PostgreSQL database. Obtain one from {@link JRag#inMemory()}, {@link JRag#sqlite(Path)} or one of the two
 * {@code JRag.postgres} methods.
 *
 * <p>A value: two are equal when they name the same kind of store and the same place. Built only by this package -
 * its constructor is package-private, so a kind of store can be added without breaking a caller.
 */
public final class JRagStore {

  /** The place a store names, with the values as the caller gave them: {@code JRagBuilder.build()} checks them. */
  sealed interface Place permits InMemory, Sqlite, PostgresUrl, PostgresPool {}

  record InMemory() implements Place {}

  record Sqlite(Path file) implements Place {}

  /** A database the pipeline connects to with a pool of its own. */
  record PostgresUrl(String jdbcUrl, String user, Secret password, String table) implements Place {}

  /** A database behind a pool the application owns. */
  record PostgresPool(DataSource dataSource, String table) implements Place {}

  private static final JRagStore IN_MEMORY = new JRagStore(new InMemory());

  final Place place;

  JRagStore(Place place) {
    this.place = place;
  }

  static JRagStore inMemory() {
    return IN_MEMORY;
  }

  /** A {@code null} file is kept, and makes the builder's {@code build()} a failed result of kind {@code VALIDATION}. */
  static JRagStore sqlite(Path file) {
    return new JRagStore(new Sqlite(file));
  }

  /** A {@code null} argument is kept, and makes {@code build()} a failed result of kind {@code VALIDATION}. */
  static JRagStore postgres(String jdbcUrl, String user, String password, String table) {
    Secret secret = password == null ? null : Secret.apply(password);
    return new JRagStore(new PostgresUrl(jdbcUrl, user, secret, table));
  }

  /** A {@code null} argument is kept, and makes {@code build()} a failed result of kind {@code VALIDATION}. */
  static JRagStore postgres(DataSource dataSource, String table) {
    return new JRagStore(new PostgresPool(dataSource, table));
  }

  /** Whether this store lives in memory, and is lost when the pipeline is closed. */
  public boolean isInMemory() {
    return place instanceof InMemory;
  }

  /** The SQLite file the vectors are kept in; empty for any other store. */
  public Optional<Path> file() {
    return place instanceof Sqlite sqlite ? Optional.ofNullable(sqlite.file()) : Optional.empty();
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof JRagStore that && place.equals(that.place);
  }

  @Override
  public int hashCode() {
    return place.hashCode();
  }

  /** Names a PostgreSQL store by its table only: a JDBC URL can carry a password. */
  @Override
  public String toString() {
    return switch (place) {
      case InMemory memory -> "JRagStore(in memory)";
      case Sqlite sqlite -> "JRagStore(sqlite " + sqlite.file() + ")";
      case PostgresUrl postgres -> "JRagStore(postgres " + postgres.table() + ")";
      case PostgresPool postgres -> "JRagStore(postgres " + postgres.table() + ")";
    };
  }
}
