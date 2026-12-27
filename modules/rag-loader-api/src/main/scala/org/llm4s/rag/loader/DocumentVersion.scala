package org.llm4s.rag.loader

/**
 * Version information for change detection.
 *
 * Used by sync operations to determine if a document has changed
 * since it was last indexed.
 *
 * @param contentHash SHA-256 hash of the content
 * @param timestamp Optional last modified timestamp (epoch ms)
 * @param etag Optional HTTP ETag for URL sources
 */
final case class DocumentVersion(
  contentHash: String,
  timestamp: Option[Long] = None,
  etag: Option[String] = None
) {

  /** Check if this version differs from another */
  def isDifferentFrom(other: DocumentVersion): Boolean =
    contentHash != other.contentHash
}

object DocumentVersion {

  /**
   * Compute version from content.
   */
  def fromContent(content: String, timestamp: Option[Long] = None): DocumentVersion = {
    val hash = org.llm4s.util.Hex.sha256(content)

    DocumentVersion(contentHash = hash, timestamp = timestamp)
  }
}
