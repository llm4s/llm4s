package org.llm4s.agent.graph.postgres

import org.llm4s.agent.encryption.{ EncryptionKeySource, EncryptionSettings }
import org.llm4s.annotation.Experimental

/**
 * What a [[PostgresLiveRelay]] sends is protected with (RFC 0015, section 8). Any role that can connect to the database
 * can `LISTEN` on the relay's channel and `NOTIFY` on it, whatever it may read of the store's tables, so there is no
 * default: a deployment that sends its users' text in plain says so.
 */
@Experimental
enum RelayProtection:
  /** Each frame is encrypted with `keys`, the store's, by an `EncryptingLiveRelay`. */
  case Sealed(keys: EncryptionKeySource, settings: EncryptionSettings = EncryptionSettings())

  /**
   * Frames are sent as they are: content, thread, tenant and run ids pass through PostgreSQL's notification queue, and
   * its server log if statements are logged, and any role that can connect can read them or send its own.
   */
  case Plaintext
