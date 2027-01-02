package org.llm4s.javaapi;

/**
 * What to cache on the provider side, set with {@link JCompletionOptions.Builder#promptCache(JPromptCache)}.
 */
public enum JPromptCacheScope {
  /** The system prompt. */
  SYSTEM,
  /** The tool definitions. */
  TOOLS,
  /** The conversation so far, up to the last message. */
  CONVERSATION
}
