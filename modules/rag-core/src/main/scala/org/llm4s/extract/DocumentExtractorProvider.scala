package org.llm4s.extract

/**
 * How `llm4s-rag-documents` hands [[DocumentExtractor.default]] its extractor, through `META-INF/services` (#4300). An
 * implementation is a `class` with a public no-argument constructor: `java.util.ServiceLoader` cannot load an `object`.
 */
private[llm4s] trait DocumentExtractorProvider {
  def extractor: DocumentExtractor
}
