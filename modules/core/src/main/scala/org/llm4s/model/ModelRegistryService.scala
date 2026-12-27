package org.llm4s.model

import org.llm4s.types.ProviderModelTypes.ProviderId
import java.util.Locale
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.annotation.Stable
import org.llm4s.error.{ ConfigurationError, ValidationError }
import org.llm4s.types.Result
import org.slf4j.LoggerFactory

import java.util.concurrent.ConcurrentHashMap

import org.llm4s.util.DurationRounding

import scala.annotation.nowarn
import scala.concurrent.duration.{ DurationInt, FiniteDuration }
import scala.io.Source
import scala.util.{ Try, Using }

/**
 * What llm4s knows about each model: its context window, output limit, prices and capabilities
 * ([[ModelMetadata]]), looked up by provider and model name.
 *
 * Provider clients read it to size a conversation to the model's context window and to price a call, so
 * [[org.llm4s.llmconnect.LLMConnect.getClient LLMConnect.getClient]] takes one as a `using` parameter; code
 * can also query it directly, for example to find the models that support a capability.
 *
 * Obtain one once, at the application's edge, and pass it on as a `given`:
 * `Llm4sConfig.modelRegistryService()` reads the `llm4s.modelRegistry` block of the application's
 * configuration (so an application can point it at its own catalogue), and [[ModelRegistryService.default]]
 * loads the catalogue bundled with llm4s without reading any configuration.
 *
 * Each instance is an immutable snapshot, so it can be shared freely and never depends on global process
 * state.
 */
@Stable
trait ModelRegistryService:
  /**
   * Finds models whose [[ModelMetadata.supports]] accepts `capability`.
   *
   * Capability names are case-insensitive but are not trimmed. Supported names include `vision`, `tools`,
   * `reasoning` and their aliases documented by [[ModelMetadata.supports]]. Result order is unspecified.
   *
   * @param capability a capability name understood by [[ModelMetadata.supports]]
   * @return matching models, or a [[org.llm4s.error.ValidationError]] on `capability` when none match,
   *         including when the capability name is unknown
   */
  def findByCapability(capability: String): Result[List[ModelMetadata]]

  /** Lists the distinct providers in sorted order; empty for an empty registry. */
  def listProviders(): List[ProviderId]

  /**
   * Finds models with exactly the given [[ModelMode]]. Result order is unspecified.
   *
   * @param mode the mode to match
   * @return matching models, or a [[org.llm4s.error.ValidationError]] on `mode` when none match
   */
  def listByMode(mode: ModelMode): Result[List[ModelMetadata]]

  /**
   * Finds models by a case-insensitive provider name, without trimming it. Result order is unspecified.
   *
   * @param provider the provider name to match
   * @return matching models, or a [[org.llm4s.error.ValidationError]] on `provider` when none match
   */
  def listByProvider(provider: ProviderId): Result[List[ModelMetadata]]

  /**
   * Looks up a model by its id, after trimming `modelId`. Matching tries, in order: an exact registry key, a
   * case-insensitive key, and a case-insensitive key with the first `provider/` prefix removed from the query.
   * It never returns a model whose id merely contains `modelId`: use [[search]] for that.
   *
   * @param modelId a registry identifier, optionally `provider/`-prefixed
   * @return the model, or a [[org.llm4s.error.ValidationError]] on `modelId` when no key matches
   */
  def lookup(modelId: ModelName): Result[ModelMetadata]

  /**
   * Tries [[lookup(modelId:org.llm4s.types.ProviderModelTypes.ModelName)* lookup]] with `provider/modelName`, then with `modelName` alone, then a model
   * whose stored provider and `modelId` equal the two arguments ignoring case. The unprefixed attempt is an exact
   * id match, so it can resolve the same model id listed under another provider (an `azure` deployment of an
   * `openai` model, say), but never a different model.
   *
   * @param provider the provider to try first
   * @param modelName the model identifier to resolve
   * @return the first successful match, or a [[org.llm4s.error.ValidationError]] on `modelId` saying
   *         "Model not found" if all attempts fail
   */
  def lookup(provider: ProviderId, modelName: ModelName): Result[ModelMetadata]

  /**
   * The models whose id contains `query`, ignoring case and surrounding whitespace, sorted by id; empty when none
   * does. For discovery (a picker, a "did you mean"), never for resolving the model a request is sent to.
   */
  def search(query: String): List[ModelMetadata]

final private[model] class DefaultModelRegistryService(
  private val metadata: Map[String, ModelMetadata],
  private[model] val fastMultipliers: Map[String, Double]
) extends ModelRegistryService:
  def this(metadata: Map[String, ModelMetadata]) = this(metadata, Map.empty)

  override def findByCapability(capability: String): Result[List[ModelMetadata]] =
    val models = metadata.values.filter(_.supports(capability)).toList
    if models.nonEmpty then Right(models)
    else Left(ValidationError("capability", s"No models found with capability: $capability"))

  override def listProviders(): List[ProviderId] =
    metadata.values.map(_.provider).toSet.toList.sorted

  override def listByMode(mode: ModelMode): Result[List[ModelMetadata]] =
    val models = metadata.values.filter(_.mode == mode).toList
    if models.nonEmpty then Right(models)
    else Left(ValidationError("mode", s"No models found for mode: ${mode.name}"))

  override def listByProvider(provider: ProviderId): Result[List[ModelMetadata]] =
    val models = metadata.values.filter(_.provider == provider).toList
    if models.nonEmpty then Right(models)
    else Left(ValidationError("provider", s"No models found for provider: $provider"))

  // The snapshot never changes, so an id that is not an exact key resolves the same way every time: a client asks
  // for its one model on every reply, and an unknown one would otherwise rescan the registry each time (#2632).
  // Bounded, because the ids come from callers: past the bound a lookup is computed and not kept.
  private val resolved = new ConcurrentHashMap[String, Result[ModelMetadata]]()

  private def memoized(key: String)(compute: => Result[ModelMetadata]): Result[ModelMetadata] =
    val known = resolved.get(key)
    if known != null then known
    else
      val result = compute
      if resolved.size < DefaultModelRegistryService.MaxMemoized then resolved.putIfAbsent(key, result): Unit
      result

  override def lookup(modelId: ModelName): Result[ModelMetadata] =
    val id = modelId.asString
    metadata.get(id.trim) match
      case Some(modelMetadata) => Right(modelMetadata)
      case None                => memoized(id)(DefaultModelRegistryService.findModel(metadata, id))

  override def lookup(provider: ProviderId, modelName: ModelName): Result[ModelMetadata] =
    val name = modelName.asString
    memoized(s"${provider.asString}\u0000$name") {
      DefaultModelRegistryService
        .findModel(metadata, s"${provider.asString}/$name")
        .orElse(DefaultModelRegistryService.findModel(metadata, name))
        .orElse(
          metadata.values
            .find(m => m.provider == provider && m.modelId.asString.equalsIgnoreCase(name))
            .toRight(ValidationError("modelId", s"Model not found: ${provider.asString}/$name"))
        )
    }

  override def search(query: String): List[ModelMetadata] =
    val needle = query.trim.toLowerCase(Locale.ROOT)
    metadata
      .collect { case (id, model) if id.toLowerCase(Locale.ROOT).contains(needle) => model }
      .toList
      .sortBy(_.modelId)

object ModelRegistryService:
  private val logger = LoggerFactory.getLogger(getClass)

  /** Looks up the rate multiplier for an already resolved model id. */
  private[llm4s] def fastMultiplier(registry: ModelRegistryService, modelId: ModelName): Option[Double] =
    registry match
      case snapshot: DefaultModelRegistryService => snapshot.fastMultipliers.get(modelId.asString)
      case _                                     => None

  /**
   * The registry of the model catalogue bundled with llm4s ([[ModelRegistryConfig.default]]), read from the
   * classpath, with curated llm4s overrides taking precedence; missing or invalid overrides are logged and leave
   * the base snapshot usable. No configuration file is consulted. This is how code that builds a provider config
   * from values satisfies the `using ModelRegistryService` of `LLMConnect.getClient` (and, through
   * `ContextWindowResolver.fromModelRegistry`, a config's `fromValues`) without an `application.conf`:
   *
   * {{{
   * for {
   *   registry <- ModelRegistryService.default()
   *   given ModelRegistryService = registry
   *   config <- OllamaConfig.fromValues("llama3", "http://localhost:11434")
   *   client <- LLMConnect.getClient(config)
   * } yield client
   * }}}
   *
   * `Llm4sConfig.modelRegistryService()` reads the `llm4s.modelRegistry` block instead, for an
   * application that points the registry at its own catalogue.
   *
   * @return the registry, or a [[org.llm4s.error.ConfigurationError]] if the base resource cannot be read or parsed
   */
  def default(): Result[ModelRegistryService] =
    fromConfig(ModelRegistryConfig.default)

  /**
   * Loads the registry from the config's [[ModelRegistrySource]]. The location is trimmed; a blank one is an error.
   * The default classpath resource receives curated overrides as in [[fromResource]].
   *
   * @param config the resource, file or URL source
   * @return the registry, or a [[org.llm4s.error.ConfigurationError]] if the location is blank or the source
   *         cannot be loaded or parsed
   */
  def fromConfig(config: ModelRegistryConfig): Result[ModelRegistryService] =
    def located(location: String)(load: String => Result[ModelRegistryService]) =
      val trimmed = location.trim
      if trimmed.isEmpty then Left(ConfigurationError("ModelRegistryConfig's metadata source is blank"))
      else load(trimmed)

    config.source match
      case ModelRegistrySource.Resource(path) => located(path)(fromResource)
      case ModelRegistrySource.File(path)     => located(path)(fromFile)
      case ModelRegistrySource.Url(url)       => located(url)(fromUrl)

  /**
   * Builds a snapshot directly from [[ModelMetadata]] values, keyed by `modelId`, without reading external data
   * or applying overrides. For duplicate identifiers the last value wins; an empty iterable is valid.
   *
   * @param models the metadata to retain
   * @return the registry directly, without additional metadata validation or a `Result` wrapper
   */
  def fromModels(models: Iterable[ModelMetadata]): ModelRegistryService =
    DefaultModelRegistryService(models.iterator.map(model => model.modelId.asString -> model).toMap)

  /**
   * Parses a JSON object mapping identifiers to [[ModelMetadata]] entries, without applying overrides.
   * The `sample_spec` key is ignored. Invalid individual model entries are logged and skipped, so a parsed
   * object can produce an empty registry.
   *
   * @param jsonContent the metadata JSON document
   * @return the registry, or a [[org.llm4s.error.ConfigurationError]] if parsing the document as an object fails
   */
  def fromJsonString(jsonContent: String): Result[ModelRegistryService] =
    readMetadataJson(jsonContent).flatMap(parseSnapshot)

  /**
   * Loads metadata JSON from a classpath resource. Curated llm4s overrides are applied only when the path
   * exactly equals [[ModelRegistryConfig.DefaultResourcePath]]; other resources are loaded without overrides.
   * Missing or invalid override resources are logged and ignored. The supplied path is not trimmed here.
   *
   * @param resourcePath the classpath resource path, resolved relative to this object's class
   * @return the registry, or a [[org.llm4s.error.ConfigurationError]] when the base resource is missing,
   *         cannot be read or cannot be parsed as a metadata object
   */
  def fromResource(resourcePath: String): Result[ModelRegistryService] =
    loadResource(resourcePath).flatMap(readMetadataJson).flatMap { base =>
      val merged =
        if resourcePath == ModelRegistryConfig.DefaultResourcePath then
          mergeOverrides(base, ModelRegistryConfig.DefaultOverridesResourcePath)
        else base
      parseSnapshot(merged)
    }

  /**
   * The key that marks an entry in the overrides file as a patch rather than a replacement.
   *
   * An override entry replaces the base entry of the same id whole, which is how a correction drops a key the base
   * should not have. An entry with `"llm4s_patch": true` instead sets only the keys it lists on the base entry, so a
   * flag litellm does not carry (such as `supports_budget_thinking`) can be added without copying, and freezing, the
   * rest of the entry. A patch for an id the base does not have is skipped with a warning: a patch cannot make a model.
   */
  private[model] val PatchKey = "llm4s_patch"

  /**
   * Layers the curated llm4s corrections at `overridesResourcePath` over a base
   * snapshot, with override entries taking precedence (see [[PatchKey]] for entries
   * that patch rather than replace). The overlay is optional: if the resource is
   * absent or unparseable the base snapshot is returned unchanged so a packaging
   * slip can never make the registry unloadable.
   */
  private[model] def mergeOverrides(base: ujson.Obj, overridesResourcePath: String): ujson.Obj =
    loadResource(overridesResourcePath).flatMap(readMetadataJson) match
      case Right(overrides) => applyOverrides(base, overrides)
      case Left(error) =>
        logger.warn(s"Skipping embedded model metadata overrides: ${error.message}")
        base

  private[model] def applyOverrides(base: ujson.Obj, overrides: ujson.Obj): ujson.Obj =
    val merged = ujson.Obj.from(base.value)
    overrides.value.foreach {
      case (modelId, patch: ujson.Obj) if patch.value.get(PatchKey).contains(ujson.True) =>
        merged.value.get(modelId) match
          case Some(entry: ujson.Obj) =>
            merged(modelId) = ujson.Obj.from(entry.value ++ patch.value.view.filterKeys(_ != PatchKey))
          case _ =>
            logger.warn(s"Skipping model metadata patch for $modelId: the base snapshot has no such model")
      case (modelId, entry) =>
        merged(modelId) = entry
    }
    merged

  /**
   * Reads a filesystem metadata JSON file and parses it as in [[fromJsonString]], without applying overrides.
   * The supplied path is not trimmed here.
   *
   * @param filePath the file to read
   * @return the registry, or a [[org.llm4s.error.ConfigurationError]] if reading or parsing the document fails
   */
  def fromFile(filePath: String): Result[ModelRegistryService] =
    loadFile(filePath).flatMap(fromJsonString)

  /**
   * Reads metadata JSON synchronously from a URL and parses it as in [[fromJsonString]], without applying overrides.
   * The supplied URL is not trimmed here.
   *
   * The connection waits at most 10 seconds to connect and 30 seconds for each read, so a host that accepts the connection
   * and never answers is a `Left`, not a call that never returns (#4014).
   *
   * @param url the URL accepted by `scala.io.Source.fromURL`
   * @return the registry, or a [[org.llm4s.error.ConfigurationError]] if opening, reading or parsing the document fails
   */
  def fromUrl(url: String): Result[ModelRegistryService] =
    loadUrl(url).flatMap(fromJsonString)

  private def loadResource(resourcePath: String): Result[String] =
    val stream = getClass.getResourceAsStream(resourcePath)
    if stream == null then Left(ConfigurationError(s"Embedded metadata not found: $resourcePath"))
    else
      Try {
        Using.resource(Source.fromInputStream(stream))(source => source.mkString)
      }.toEither.left
        .map(e => ConfigurationError(s"Failed to load embedded metadata: ${e.getMessage}"))

  private def loadFile(filePath: String): Result[String] =
    Try {
      Using.resource(Source.fromFile(filePath))(source => source.mkString)
    }.toEither.left
      .map(e => ConfigurationError(s"Failed to load model metadata from $filePath: ${e.getMessage}"))

  /** How long [[fromUrl]] waits to connect to the registry's host (#4014). */
  private[model] val UrlConnectTimeout: FiniteDuration = 10.seconds

  /** How long [[fromUrl]] waits for each read from the registry's host: the longest pause, not the whole download. */
  private[model] val UrlReadTimeout: FiniteDuration = 30.seconds

  private def loadUrl(url: String): Result[String] = readUrl(url, UrlConnectTimeout, UrlReadTimeout)

  /**
   * `url`'s text, read as `Source.fromURL` read it but with these timeouts: `Source.fromURL` sets none, so a host that
   * never answered blocked the caller forever (#4014).
   */
  @nowarn("cat=deprecation") // `new URL` accepts what `Source.fromURL` accepted; `URI.create` refuses some of it
  private[model] def readUrl(url: String, connectTimeout: FiniteDuration, readTimeout: FiniteDuration): Result[String] =
    Try {
      val connection = new java.net.URL(url).openConnection()
      connection.setConnectTimeout(DurationRounding.ceilMillisInt(connectTimeout))
      connection.setReadTimeout(DurationRounding.ceilMillisInt(readTimeout))
      Using.resource(Source.fromInputStream(connection.getInputStream))(source => source.mkString)
    }.toEither.left
      .map(e => ConfigurationError(s"Failed to load model metadata from $url: ${e.getMessage}"))

  private[model] def parseMetadataJson(content: String): Result[Map[String, ModelMetadata]] =
    readMetadataJson(content).flatMap(parseMetadataEntries)

  private def readMetadataJson(content: String): Result[ujson.Obj] =
    Try(ujson.read(content).obj).toEither.left
      .map(e => ConfigurationError(s"Failed to parse metadata JSON: ${e.getMessage}"))
      .map(ujson.Obj.from(_))

  private def parseSnapshot(json: ujson.Obj): Result[ModelRegistryService] =
    parseMetadataEntries(json).map { metadata =>
      val fastMultipliers = metadata.keysIterator.flatMap { modelId =>
        json
          .value(modelId)
          .objOpt
          .flatMap(_.get("provider_specific_entry"))
          .flatMap(_.objOpt)
          .flatMap(_.get("fast"))
          .flatMap(_.numOpt)
          .filter(multiplier => multiplier.isFinite && multiplier > 0)
          .map(modelId -> _)
      }.toMap
      DefaultModelRegistryService(metadata, fastMultipliers)
    }

  private def parseMetadataEntries(json: ujson.Obj): Result[Map[String, ModelMetadata]] =
    Try {
      val modelEntries = json.value.view.filterKeys(_ != "sample_spec").toMap

      modelEntries.flatMap { case (modelId, data) =>
        ModelMetadata.fromJson(ModelName(modelId), data) match
          case Right(modelMetadata) => Some(modelId -> modelMetadata)
          case Left(error) =>
            logger.warn(s"Skipping model $modelId: ${error.message}")
            None
      }.toMap
    }.toEither.left.map(e => ConfigurationError(s"Failed to parse metadata JSON: ${e.getMessage}"))

private object DefaultModelRegistryService:

  /** The most lookups of ids that are not exact keys one registry remembers (#2632). */
  val MaxMemoized: Int = 1024

  def findModel(
    metadata: Map[String, ModelMetadata],
    modelId: String
  ): Result[ModelMetadata] =
    val normalized = modelId.trim

    metadata.get(normalized) match
      case Some(modelMetadata) => Right(modelMetadata)
      case None =>
        metadata.find(_._1.equalsIgnoreCase(normalized)) match
          case Some((_, modelMetadata)) => Right(modelMetadata)
          case None =>
            val withoutProvider =
              if normalized.contains("/") then normalized.split("/", 2).last
              else normalized

            metadata
              .find(_._1.equalsIgnoreCase(withoutProvider))
              .map(_._2)
              .toRight(ValidationError("modelId", s"Model not found: $normalized"))
