package org.llm4s.llmconnect.caching

import org.llm4s.llmconnect.model.Completion
import java.time.Instant

/**
 * An entry in the [[CachingLLMClient]] semantic cache.
 *
 * @param embedding  embedding vector of the query that produced this entry, compared by cosine similarity
 * @param response   the [[org.llm4s.llmconnect.model.Completion]] returned on a hit
 * @param timestamp  when the entry was stored, compared against [[CacheConfig.ttl]]
 * @param key        the [[CompletionCacheKey]] of the options that produced `response`, built once when the entry
 *                   is stored; a hit requires an equal key
 */
final private[caching] case class CacheEntry(
  embedding: Seq[Double],
  response: Completion,
  timestamp: Instant,
  key: CompletionCacheKey
)
