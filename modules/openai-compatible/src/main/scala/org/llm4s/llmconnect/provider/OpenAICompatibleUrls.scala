package org.llm4s.llmconnect.provider

import org.llm4s.types.ProviderModelTypes.BaseUrl

/**
 * Joins a configured base URL and a request path. Not every provider's config drops a trailing slash
 * from its base URL (DeepSeek, Z.ai, xAI and OpenRouter keep it), so `https://api.x.ai/v1/` would
 * otherwise be sent to `https://api.x.ai/v1//chat/completions` (#3646).
 */
private[llm4s] object OpenAICompatibleUrls:

  /** The base URL without trailing slashes. */
  def apiBase(baseUrl: BaseUrl): BaseUrl = BaseUrl(baseUrl.asUrl.reverse.dropWhile(_ == '/').reverse)

  /** The base URL without trailing slashes, followed by `path` (which starts with `/`). */
  def endpoint(baseUrl: BaseUrl, path: String): String = s"${apiBase(baseUrl).asUrl}$path"
