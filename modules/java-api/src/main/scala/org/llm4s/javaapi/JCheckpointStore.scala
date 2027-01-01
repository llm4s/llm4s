package org.llm4s.javaapi

import org.llm4s.agent.graph.Checkpointer
import org.llm4s.agent.graph.spi.CheckpointStore

/**
 * An open store of agent conversations, from [[JCheckpointers]] (#4499). Give its [[checkpointer]] to
 * [[JAgentBuilder.checkpointer]]; several agents can share one store.
 *
 * Close it when the application stops, after the last turn has ended. A turn run after that is a failed result.
 */
final class JCheckpointStore private[javaapi] (token: FacadeToken, store: CheckpointStore) extends AutoCloseable {

  FacadeToken.check(token, "JCheckpointStore")

  /** Where an agent keeps its threads: for [[JAgentBuilder.checkpointer]], or a `Checkpointer` bean in Spring. */
  def checkpointer(): Checkpointer = store.checkpointer

  /** Releases the file or the connection pool; only the first call does anything. The conversations stay stored. */
  override def close(): Unit = store.close()

  /** The kind of store, never where it is. */
  override def toString: String = s"JCheckpointStore(${store.kind})"
}
