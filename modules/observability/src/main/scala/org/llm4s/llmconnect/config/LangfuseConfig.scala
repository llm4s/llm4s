package org.llm4s.llmconnect.config

import org.llm4s.security.Secret
import org.llm4s.trace.TracingMode

/**
 * Connection and metadata settings for the Langfuse tracing backend.
 *
 * Read from the `llm4s.tracing.langfuse` block, which `llm4s-observability`'s
 * `reference.conf` binds to `LANGFUSE_URL`, `LANGFUSE_PUBLIC_KEY`,
 * `LANGFUSE_SECRET_KEY`, `LANGFUSE_ENV`, `LANGFUSE_RELEASE` and `LANGFUSE_VERSION`.
 * With `TRACING_MODE=langfuse` that block reaches the backend as
 * `TracingSettings.extras` ([[LangfuseConfig.fromExtras]]); to read it whatever the
 * mode, use `org.llm4s.config.LangfuseConfigLoader`.
 *
 * This lived in `llm4s-core` until slice 6 (#1133), as `TracingSettings.langfuse`.
 * The package is unchanged.
 *
 * `toString` redacts both keys so that the config can be safely logged.
 *
 * @param url       the Langfuse host, Langfuse Cloud or a self-hosted server's base URL; defaults to
 *                  [[LangfuseConfig.DEFAULT_URL]]. Each request appends its own path (`/api/public/otel/v1/traces`,
 *                  `/api/public/scores`); a URL ending in one of Langfuse's API paths, such as the legacy
 *                  `/api/public/ingestion`, names the host it is on (#2883)
 * @param publicKey Langfuse public API key; the backend refuses to start without it
 * @param secretKey Langfuse secret API key; redacted in `toString`
 * @param env       deployment environment tag attached to every trace; defaults to `"production"`
 * @param release   application release identifier forwarded to Langfuse; defaults to `"1.0.0"`
 * @param version   SDK/integration version forwarded to Langfuse; defaults to `"1.0.0"`
 * @param publicTraces whether traces are sent `public`, which lets anyone holding a trace's URL read it without
 *                  signing in to Langfuse; `llm4s.tracing.langfuse.public`, false unless that is `true` (#2828)
 * @param captureContent whether the content of an agent run - each traced model call's messages and each tool call's
 *                  arguments and result, placed in the run's trace - is recorded (#2950);
 *                  `llm4s.tracing.langfuse.captureContent`, bound to `OTEL_INSTRUMENTATION_GENAI_CAPTURE_MESSAGE_CONTENT`
 *                  as the OpenTelemetry and file backends' is, false unless that is `true`
 */
case class LangfuseConfig(
  url: String = LangfuseConfig.DEFAULT_URL,
  publicKey: Option[Secret] = None,
  secretKey: Option[Secret] = None,
  env: String = LangfuseConfig.DEFAULT_ENV,
  release: String = LangfuseConfig.DEFAULT_RELEASE,
  version: String = LangfuseConfig.DEFAULT_VERSION,
  publicTraces: Boolean = false,
  captureContent: Boolean = false
) {
  override def toString: String =
    s"LangfuseConfig(url=$url, publicKey=$publicKey, secretKey=$secretKey, " +
      s"env=$env, release=$release, version=$version, publicTraces=$publicTraces, captureContent=$captureContent)"
}

object LangfuseConfig {

  /** The mode Langfuse is registered under: `TRACING_MODE=langfuse`. */
  val Mode: TracingMode = TracingMode.Named("langfuse")

  /** Langfuse Cloud (EU). This was `DefaultConfig.DEFAULT_LANGFUSE_URL` in `llm4s-core`. */
  val DEFAULT_URL = "https://cloud.langfuse.com"

  /** This was `DefaultConfig.DEFAULT_LANGFUSE_ENV` in `llm4s-core`. */
  val DEFAULT_ENV = "production"

  /** This was `DefaultConfig.DEFAULT_LANGFUSE_RELEASE` in `llm4s-core`. */
  val DEFAULT_RELEASE = "1.0.0"

  /** This was `DefaultConfig.DEFAULT_LANGFUSE_VERSION` in `llm4s-core`. */
  val DEFAULT_VERSION = "1.0.0"

  /**
   * Builds the config from the `llm4s.tracing.langfuse` block, as
   * `TracingSettings.extras` carries it when `TRACING_MODE=langfuse`.
   *
   * Values are trimmed, and a blank one counts as unset, so that an empty
   * `LANGFUSE_PUBLIC_KEY=` does not pass for a key. Unset values take the defaults above.
   * `public` is read as true only when it is `true` (in any case): any other value leaves traces private.
   */
  def fromExtras(extras: Map[String, String]): LangfuseConfig = {
    def value(key: String): Option[String] = extras.get(key).map(_.trim).filter(_.nonEmpty)
    LangfuseConfig(
      url = value("url").getOrElse(DEFAULT_URL),
      publicKey = value("publicKey").map(Secret(_)),
      secretKey = value("secretKey").map(Secret(_)),
      env = value("env").getOrElse(DEFAULT_ENV),
      release = value("release").getOrElse(DEFAULT_RELEASE),
      version = value("version").getOrElse(DEFAULT_VERSION),
      publicTraces = value("public").exists(_.equalsIgnoreCase("true")),
      captureContent = value("captureContent").exists(_.equalsIgnoreCase("true"))
    )
  }
}
