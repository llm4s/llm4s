package org.llm4s.imagegeneration.provider

/**
 * Builds image-generation endpoint URLs from a configured base URL.
 *
 * A base URL is often written with a trailing slash (`http://localhost:7860/`). Joining it to a path such as
 * `/sdapi/v1/txt2img` by plain interpolation gives `http://localhost:7860//sdapi/v1/txt2img`, so the trailing slashes
 * are removed first, as `OllamaUrls.endpoint` does for Ollama ([[https://github.com/llm4s/llm4s/issues/4086 #4086]]).
 */
private[imagegeneration] object ImageUrls {

  /** `baseUrl` without its trailing slashes. */
  def withoutTrailingSlashes(baseUrl: String): String = baseUrl.reverse.dropWhile(_ == '/').reverse

  /** `baseUrl` without its trailing slashes, followed by `path`, which starts with `/`. */
  def endpoint(baseUrl: String, path: String): String = s"${withoutTrailingSlashes(baseUrl)}$path"
}
