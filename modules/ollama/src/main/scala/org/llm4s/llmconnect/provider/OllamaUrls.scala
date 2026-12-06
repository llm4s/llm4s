package org.llm4s.llmconnect.provider

import org.llm4s.types.ProviderModelTypes.BaseUrl

/**
 * Builds Ollama endpoint URLs from a configured base URL.
 *
 * A base URL is often written with a trailing slash (`OLLAMA_BASE_URL=http://localhost:11434/`).
 * Joining it to a path such as `/api/chat` by plain interpolation gives `http://localhost:11434//api/chat`,
 * which Ollama does not route as `/api/chat`, so the trailing slashes are removed first
 * ([[https://github.com/llm4s/llm4s/issues/3647 #3647]]).
 */
private[llm4s] object OllamaUrls:

  /** `baseUrl` without its trailing slashes, followed by `path`, which starts with `/`. */
  def endpoint(baseUrl: BaseUrl, path: String): String =
    s"${baseUrl.asUrl.reverse.dropWhile(_ == '/').reverse}$path"
