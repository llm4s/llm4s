package org.llm4s.javaapi.rag;

/**
 * How {@link JRag} splits a document into chunks, for {@link JRagBuilder#chunking(JRagChunking, int, int)} (#3021).
 */
public enum JRagChunking {
  /** Fixed-size pieces of about the chunk size, cut wherever the size falls. */
  SIMPLE,
  /** Pieces that end at a sentence where they can: the default. */
  SENTENCE,
  /** Pieces that follow a Markdown document's headings, paragraphs and code blocks. */
  MARKDOWN,
  /**
   * Pieces that end where the topic changes, found by embedding each sentence with the builder's embedding client:
   * better boundaries, at the cost of an embedding call per sentence at ingest.
   */
  SEMANTIC
}
