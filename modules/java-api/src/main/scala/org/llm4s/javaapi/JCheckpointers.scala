package org.llm4s.javaapi

import java.nio.file.Path

/**
 * Stores that keep an agent's conversations when the application stops (#4499), so that a new process continues one by
 * its id:
 *
 * {{{
 * JCheckpointStore store = JCheckpointers.sqlite(Path.of("chats.db")).get();
 * JAgent agent = Llm4s.agentBuilder("support", client).checkpointer(store.checkpointer()).build().get();
 * agent.run("customer-42", "What did I ask you yesterday?");
 * }}}
 *
 * Each store is in a module of its own, which the application declares: `llm4s-agent-checkpoint-sqlite` or
 * `llm4s-agent-checkpoint-postgres`. Without it the result is a failure naming the dependency to add. No method throws:
 * a `null` or blank argument, or a store that cannot be opened, is a failed result.
 */
object JCheckpointers {

  /**
   * A store in one SQLite file, which the processes of one machine can share. The file is created if it does not exist;
   * its directory must exist.
   */
  def sqlite(file: Path): LlmResult[JCheckpointStore] = CheckpointerBuilds.sqlite(file)

  /** A store in the schema `llm4s` of a PostgreSQL database; otherwise as the other `postgres`. */
  def postgres(jdbcUrl: String, user: String, password: String): LlmResult[JCheckpointStore] =
    CheckpointerBuilds.postgres(jdbcUrl, user, password, None)

  /**
   * A store in `schema` of a PostgreSQL database, which several machines can share. The schema and its tables are
   * created if they do not exist. The store opens a connection pool, and [[JCheckpointStore.close]] closes it.
   *
   * @param jdbcUrl `jdbc:postgresql://host:port/database`, without a password in it
   * @param password the user's password; empty if the server asks for none
   */
  def postgres(jdbcUrl: String, user: String, password: String, schema: String): LlmResult[JCheckpointStore] =
    CheckpointerBuilds.postgres(jdbcUrl, user, password, Some(schema))
}
