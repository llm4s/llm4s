package org.llm4s.config

import org.llm4s.error.ConfigurationError
import java.util.Locale
import org.llm4s.llmconnect.auth.ApiKeyProvider
import org.llm4s.llmconnect.config.{ EmbeddingProviderConfig, ProviderTimeouts }
import org.llm4s.llmconnect.spi.{
  EmbeddingConfigContext,
  EmbeddingConfigSpec,
  EmbeddingProviderDescriptor,
  EmbeddingProviderSection,
  ProviderRegistry
}
import org.llm4s.security.Secret
import org.llm4s.types.ProviderModelTypes.{ BaseUrl, ModelName, ProviderId }
import org.llm4s.types.Result
import pureconfig.error.ConvertFailure
import pureconfig.{ ConfigReader => PureConfigReader, ConfigSource }

/**
 * Internal PureConfig-based loader for embeddings provider configuration.
 *
 * This is kept separate from Llm4sConfig to keep that façade slim; external
 * code should use Llm4sConfig.embeddings() and Llm4sConfig.textEmbeddingModel()
 * rather than this object directly.
 *
 * It knows the ''shape'' of an embedding provider's section - `apiKey`,
 * `baseUrl`, `model` - and nothing about which providers exist. Selecting one,
 * and making sense of its section, is the provider's own job, reached through
 * [[org.llm4s.llmconnect.spi.EmbeddingProviderDescriptor]]. Before that it held
 * a typed case class, a PureConfig reader, a builder and two `match` arms per
 * provider, so a third-party embedding provider was unreachable however it was
 * registered.
 */
private[config] object EmbeddingsConfigLoader {

  /** The part of `llm4s.embeddings` that is not a provider section. */
  final private case class EmbeddingsSection(
    model: Option[String],   // provider/model (e.g., openai/text-embedding-3-small)
    provider: Option[String] // the removed provider-only form, read only to report it
  )

  final private case class EmbeddingsRoot(embeddings: Option[EmbeddingsSection])

  // ---- PureConfig readers for internal shapes ----

  implicit private val embeddingsSectionReader: PureConfigReader[EmbeddingsSection] =
    PureConfigReader.forProduct2("model", "provider")(EmbeddingsSection.apply)

  implicit private val embeddingsRootReader: PureConfigReader[EmbeddingsRoot] =
    PureConfigReader.forProduct1("embeddings")(EmbeddingsRoot.apply)

  /** A key as written, trimmed and registered for redaction where it is read. */
  implicit private val secretReader: PureConfigReader[Secret] =
    PureConfigReader[String].map(raw => Secret(raw.trim))

  /** The uniform `llm4s.embeddings.<id>` shape, read for whichever provider was selected. */
  implicit private val providerSectionReader: PureConfigReader[EmbeddingProviderSection] =
    PureConfigReader.fromCursor { cursor =>
      for
        objCursor <- cursor.asObjectCursor
        fields <- PureConfigReader
          .forProduct2("apiKey", "baseUrl")((apiKey: Option[Secret], baseUrl: Option[String]) =>
            EmbeddingProviderSection(apiKey, baseUrl.map(BaseUrl(_)))
          )
          .from(objCursor)
        timeouts <- ProviderTimeoutsReader.read(objCursor)
      yield fields.withTimeouts(timeouts.getOrElse(ProviderTimeouts.default))
    }

  // ---- Public API used by Llm4sConfig ----

  /** Load active embeddings provider and its config from the given source under llm4s.embeddings.*. */
  def loadProvider(source: ConfigSource)(using ProviderRegistry): Result[EmbeddingProviderConfig] = {
    val rootEither = source.at("llm4s").load[EmbeddingsRoot]

    rootEither.left
      .map { failures =>
        val msg = failures.toList.map(_.description).mkString("; ")
        ConfigurationError(s"Failed to load llm4s embeddings config via PureConfig: $msg")
      }
      .flatMap(buildEmbeddingsConfig(_, source))
  }

  /**
   * Loads the embedding provider config for `modelSpec`, `provider/model`, rather than for the model
   * `llm4s.embeddings.model` selects: the provider's section and key are read from `source` as for that one, and the
   * model is `modelSpec`'s. `llm4s.embeddings.model` itself is not read, so it need not be set.
   */
  def loadProviderFor(source: ConfigSource, modelSpec: String)(using
    ProviderRegistry
  ): Result[EmbeddingProviderConfig] =
    unified(Option(modelSpec).getOrElse(""), None).flatMap(configFor(_, source))

  // ---- Internal helpers ----

  private def buildEmbeddingsConfig(
    root: EmbeddingsRoot,
    source: ConfigSource
  )(using registry: ProviderRegistry): Result[EmbeddingProviderConfig] = {
    val emb = root.embeddings.getOrElse(EmbeddingsSection(None, None))

    // `EMBEDDING_MODEL=provider/model` is the only selector. A section still selecting the provider alone
    // through `llm4s.embeddings.provider` (once bound to EMBEDDING_PROVIDER) is told so rather than
    // reported as having no embedding config at all.
    val selection: Result[Selection] =
      trimmed(emb.model) match {
        case Some(modelSpec) => unified(modelSpec, Some(UnifiedModelPath))
        case None =>
          Left(
            ConfigurationError(
              trimmed(emb.provider).fold(
                "Missing embedding config: set EMBEDDING_MODEL (llm4s.embeddings.model) to provider/model, " +
                  "e.g. openai/text-embedding-3-small"
              )(provider =>
                s"$RemovedProviderPath ('$provider') is no longer read: set EMBEDDING_MODEL ($UnifiedModelPath) " +
                  s"to provider/model, e.g. $provider/<model>, and remove $RemovedProviderPath"
              )
            )
          )
      }

    selection.flatMap(configFor(_, source))
  }

  /** `modelSpec`, `provider/model`, as a selection; `origin` is the config path it came from, if any. */
  private def unified(modelSpec: String, origin: Option[String]): Result[Selection] =
    modelSpec.trim.split("/", 2) match {
      case Array(provider, model) if provider.nonEmpty && model.nonEmpty =>
        Right(Selection(provider.toLowerCase(Locale.ROOT), Some(model), origin))
      case _ =>
        Left(
          ConfigurationError(
            s"Invalid embedding model format: '$modelSpec'. Expected 'provider/model' (e.g., openai/text-embedding-3-small)"
          )
        )
    }

  /** The selected provider's config: its section and key read from `source`. */
  private def configFor(selected: Selection, source: ConfigSource)(using
    registry: ProviderRegistry
  ): Result[EmbeddingProviderConfig] =
    // Bound whole rather than destructured in the generator: `Either` has no
    // `withFilter`, so a pattern-matching generator does not compile.
    for {
      descriptor <- resolve(selected, registry)
      section    <- readSection(source, descriptor)
      extras     <- readExtras(source, descriptor)
      keyFile    <- readApiKeyFile(source, descriptor)
      resolved   <- resolveApiKey(section, keyFile, descriptor, source)
      config <- descriptor.buildConfig(
        section.withApiKey(resolved.map(_.value)).withExtras(extras),
        EmbeddingConfigContext(selected.modelOverride.map(ModelName(_)))
      )
      network <- HttpNetworkReader.load(source)
      // The timeouts block is read once, for every provider, as a chat section's is; the proxy and TLS
      // settings are `llm4s.http`'s.
    } yield {
      resolved.foreach(SharedCredentials.logSource(EmbeddingConfigSpec.sectionPath(descriptor.id), _))
      // A key read from a file - the block's own `apiKeyFile` or the vendor's shared one - is read again per
      // request, so a key the secret manager rotates is used without reloading (#2478).
      // The id is the descriptor's canonical one whatever its `buildConfig` set, so the config resolves to it.
      config
        .withProviderId(descriptor.id)
        .withTimeouts(section.timeouts)
        .withNetwork(network)
        .withApiKeyProvider(resolved.flatMap(_.file).map(ApiKeyProvider.file))
    }

  private val UnifiedModelPath    = "llm4s.embeddings.model"
  private val RemovedProviderPath = "llm4s.embeddings.provider"

  /**
   * Which provider was asked for, and which setting asked for it.
   *
   * @param provider      the configured provider name, lowercased; not yet canonical.
   * @param modelOverride the `<model>` half of the `provider/model` selector.
   * @param origin        the config path the selection came from, or none for a model the caller
   *                      passed, against which an unregistered provider is reported.
   */
  final private case class Selection(provider: String, modelOverride: Option[String], origin: Option[String])

  /**
   * The descriptor for a configured provider name, or an error naming what is registered.
   *
   * The message is the registry's own, which carries the discovery summary: an embedding
   * provider that was never added to the classpath and one whose module failed to load
   * look identical from here otherwise.
   */
  private def resolve(selection: Selection, registry: ProviderRegistry): Result[EmbeddingProviderDescriptor] =
    registry.resolveEmbedding(ProviderId(selection.provider), selection.origin)

  /**
   * Reads `llm4s.embeddings.<id>`, treating an absent section as an empty one.
   *
   * A provider whose defaults cover everything needs no section at all, and a
   * missing section must not be reported as a config failure.
   */
  private def readSection(
    source: ConfigSource,
    descriptor: EmbeddingProviderDescriptor
  ): Result[EmbeddingProviderSection] = {
    // Built by `sectionPath`, which quotes a provider id containing a dot rather than
    // letting it read as a nested path.
    val path = EmbeddingConfigSpec.sectionPath(descriptor.id)
    val at   = source.at(path)
    if (!at.value().isRight) Right(EmbeddingProviderSection())
    else
      removedModel(source, descriptor).flatMap(_ =>
        at.load[EmbeddingProviderSection]
          .left
          .map { failures =>
            // The path says which key a failure is about, which its description alone ("Cannot convert
            // 'soon' to ...FiniteDuration") does not.
            val msg = failures.toList
              .map {
                case failure: ConvertFailure if failure.path.nonEmpty => s"${failure.path}: ${failure.description}"
                case failure                                          => failure.description
              }
              .mkString("; ")
            ConfigurationError(s"Failed to load $path via PureConfig: $msg")
          }
          .flatMap { section =>
            ProviderTimeouts
              .validatedAt(s"$path.timeouts", section.timeouts.request, section.timeouts.stream)
              .map(_ => section)
          }
          .flatMap { section =>
            // A blank baseUrl is unset, so the provider's default applies; any other must be an http(s) URL (#2347).
            trimmed(section.baseUrl.map(_.asUrl))
              .fold[Result[EmbeddingProviderSection]](Right(section))(url =>
                BaseUrlValidation
                  .validate(EmbeddingConfigSpec.fieldPath(descriptor.id, "baseUrl"), url)
                  .map(_ => section)
              )
          }
      )
  }

  /**
   * Refuses a section that still sets `model` (#2835): the model is the `<model>` half of `EMBEDDING_MODEL`, and a
   * section's own was read only by the removed `EMBEDDING_PROVIDER` form. A `null` or an unset `${?VAR}` is absent.
   */
  private def removedModel(source: ConfigSource, descriptor: EmbeddingProviderDescriptor): Result[Unit] = {
    val path = EmbeddingConfigSpec.fieldPath(descriptor.id, "model")
    trimmed(source.at(path).load[Option[String]].toOption.flatten) match {
      case None => Right(())
      case Some(model) =>
        val id = descriptor.id.asString
        Left(
          ConfigurationError(
            s"$path ('$model') is no longer read: set EMBEDDING_MODEL ($UnifiedModelPath) to $id/<model>, " +
              s"e.g. $id/$model, and remove $path"
          )
        )
    }
  }

  /**
   * The section's own key, or else the vendor's shared `llm4s.credentials.<id>.apiKey`.
   *
   * The read happens here, not in the descriptor, because `org.llm4s.config` is the only
   * package allowed to touch raw configuration - everywhere else consumes typed settings
   * handed to it. The id is the descriptor's canonical one, so `EMBEDDING_MODEL=voyageai/...`
   * finds `llm4s.credentials.voyage`.
   */
  private def resolveApiKey(
    section: EmbeddingProviderSection,
    keyFile: Option[java.nio.file.Path],
    descriptor: EmbeddingProviderDescriptor,
    source: ConfigSource
  ): Result[Option[SharedCredentials.Resolved]] =
    // An unreadable credentials entry fails only a section that falls back to it.
    SharedCredentials
      .read(source)
      .resolve(
        section.apiKey.map(_.reveal),
        EmbeddingConfigSpec.fieldPath(descriptor.id, "apiKey"),
        descriptor.id,
        keyFile,
        descriptor.configSpec.apiKeyEnv
      )

  /**
   * The block's `apiKeyFile`, made absolute: a file holding the key (#2478). Read beside the section rather than
   * into [[org.llm4s.llmconnect.spi.EmbeddingProviderSection]], since a descriptor is handed the key the file holds
   * and never needs the path. A `null` or an unset `${?VAR}` is absent.
   */
  private def readApiKeyFile(
    source: ConfigSource,
    descriptor: EmbeddingProviderDescriptor
  ): Result[Option[java.nio.file.Path]] = {
    val path = EmbeddingConfigSpec.fieldPath(descriptor.id, "apiKeyFile")
    val at   = source.at(path)
    if (at.value().isLeft) Right(None)
    else
      at.load[Option[String]]
        .left
        .map(failures =>
          ConfigurationError(s"Failed to read $path: ${failures.toList.map(_.description).mkString("; ")}")
        )
        .flatMap(SharedCredentials.keyFilePath(_, path))
  }

  /**
   * The provider-specific keys the provider declares in `EmbeddingConfigSpec.extras`, read from its section:
   * each one's value, else its default. A blank value, a `null` or an unset `${?VAR}` is absent. A required key
   * with neither is an error naming every such key, as a chat section's is; a key the provider does not declare
   * is not read, so the section's other keys are ignored as they always were.
   */
  private def readExtras(
    source: ConfigSource,
    descriptor: EmbeddingProviderDescriptor
  ): Result[Map[String, String]] = {
    val id      = descriptor.id
    val keys    = descriptor.configSpec.extras
    val clashes = keys.map(_.name).filter(EmbeddingConfigSpec.BuiltinKeys.contains)
    if (clashes.nonEmpty)
      Left(
        ConfigurationError(
          s"Embedding provider '${id.asString}' declares ${clashes.mkString(", ")} as provider-specific key(s), " +
            "but every section has them; rename them in its EmbeddingConfigSpec.extras"
        )
      )
    else {
      val read = keys.map { key =>
        val path = EmbeddingConfigSpec.fieldPath(id, key.name)
        val at   = source.at(path)
        val value: Result[Option[String]] =
          if (at.value().isLeft) Right(None)
          else
            at.load[Option[String]]
              .left
              .map(failures =>
                ConfigurationError(s"Failed to read $path: ${failures.toList.map(_.description).mkString("; ")}")
              )
        value.map(found => key -> trimmed(found).orElse(key.default))
      }
      read.collectFirst { case Left(error) => error } match {
        case Some(error) => Left(error)
        case None =>
          val resolved = read.collect { case Right(pair) => pair }
          val missing  = resolved.collect { case (key, None) if key.required => key }
          if (missing.isEmpty) Right(resolved.collect { case (key, Some(value)) => key.name -> value }.toMap)
          else {
            val lines = missing.map { key =>
              val env = key.env.fold("")(variable =>
                s"; to read it from $variable, add ${key.name} = $${?$variable} to the section"
              )
              s"  - ${key.name}: ${key.description} (set it in application.conf under " +
                s"${EmbeddingConfigSpec.fieldPath(id, key.name)}$env)"
            }
            Left(
              ConfigurationError(
                s"Embedding provider '${id.asString}' is missing required fields:\n${lines.mkString("\n")}"
              )
            )
          }
      }
    }
  }

  private def trimmed(value: Option[String]): Option[String] =
    value.map(_.trim).filter(_.nonEmpty)

}
