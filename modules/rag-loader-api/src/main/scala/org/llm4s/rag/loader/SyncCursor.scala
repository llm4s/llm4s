package org.llm4s.rag.loader

import org.llm4s.annotation.Experimental

/**
 * Where a [[SourceConnector]] continues: opaque text that only the connector that made it understands. The caller
 * stores `value` and hands it back with `SyncCursor(value)`. It holds no credentials.
 *
 * An opaque type over `String`: no wrapper at runtime.
 */
@Experimental
opaque type SyncCursor = String

/** Companion for the [[SyncCursor]] opaque type. */
@Experimental
object SyncCursor {
  def apply(value: String): SyncCursor = value

  extension (cursor: SyncCursor) def value: String = cursor
}
