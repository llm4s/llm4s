package org.llm4s.javaapi;

/**
 * How long the provider keeps the cache, set with {@link JCompletionOptions.Builder#promptCache(JPromptCache)}.
 */
public enum JPromptCacheTtl {
  /** The provider's short lifetime: 5 minutes on Anthropic, refreshed on each read. */
  SHORT,
  /** The provider's long lifetime: 1 hour on Anthropic, at a higher write price. */
  LONG
}