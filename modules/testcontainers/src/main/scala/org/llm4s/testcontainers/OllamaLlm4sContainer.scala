package org.llm4s.testcontainers

import com.github.dockerjava.api.model.{ Bind, Volume }
import com.github.dockerjava.api.command.InspectContainerResponse
import org.llm4s.annotation.Experimental
import org.llm4s.llmconnect.config.{ EmbeddingProviderConfig, OllamaConfig, ProviderConfig }
import org.llm4s.llmconnect.provider.OllamaEmbeddingProvider
import org.llm4s.types.ProviderModelTypes.{ BaseUrl, ModelName }
import org.llm4s.types.Result
import org.slf4j.LoggerFactory
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.ollama.OllamaContainer
import org.testcontainers.utility.DockerImageName

import java.net.{ HttpURLConnection, URI }
import scala.io.Source
import scala.jdk.CollectionConverters.*
import scala.util.{ Try, Using }

/**
 * Testcontainers wrapper for Ollama that pulls the requested models once, caches them in a named Docker volume across
 * runs, and returns typed llm4s `OllamaConfig` / `ProviderConfig` and `EmbeddingProviderConfig` values pointing
 * at the container's mapped port.
 *
 * Extends Testcontainers' `OllamaContainer` so it works directly with JUnit 5 `@Testcontainers` / `@Container`,
 * Scala `Using.resource`, and Spring Boot `@ServiceConnection`.
 *
 * Example (Scala):
 * {{{
 * Using.resource(OllamaLlm4sContainer().withChatModel("qwen2.5:0.5b")) { ollama =>
 *   ollama.start()
 *   val config: ProviderConfig = ollama.providerConfig
 *   ...
 * }
 * }}}
 *
 * @param configuredImage Docker image name (defaults to [[Llm4sContainerDefaults.OllamaImage]]).
 */
@Experimental
class OllamaLlm4sContainer(val configuredImage: DockerImageName) extends OllamaContainer(configuredImage) {

  private val logger = LoggerFactory.getLogger(getClass)

  private var chatModelName: Option[String]      = Some(Llm4sContainerDefaults.OllamaDefaultChatModel)
  private var embeddingModelName: Option[String] = None
  private var extraModels: Vector[String]        = Vector.empty
  private var cacheVolume: Option[String]        = Some(Llm4sContainerDefaults.OllamaModelCacheVolume)
  private var cacheApplied: Boolean              = false

  /** Secondary constructor accepting a raw image string, validated before parsing. */
  def this(imageName: String) =
    this(ContainerChecks.parseImage(imageName, Llm4sContainerDefaults.OllamaRepository))

  /** Zero-argument constructor using [[Llm4sContainerDefaults.OllamaImage]]. */
  def this() = this(Llm4sContainerDefaults.OllamaImage)

  setWaitStrategy(
    Wait
      .forHttp("/api/tags")
      .forPort(Llm4sContainerDefaults.OllamaPort)
      .forStatusCode(200)
  )

  /**
   * Configures the chat model pulled on `start()` and returned by [[providerConfig]] / [[ollamaConfig]].
   *
   * Replaces any previously configured chat model.
   */
  def withChatModel(model: String): this.type = {
    chatModelName = Some(ContainerChecks.requireToken("Ollama chat model", model))
    this
  }

  /** Disables automatic pulling of a default chat model on `start()`. */
  def withoutChatModel(): this.type = {
    chatModelName = None
    this
  }

  /**
   * Configures the embedding model pulled on `start()` and returned by [[embeddingConfig]].
   */
  def withEmbeddingModel(model: String): this.type = {
    embeddingModelName = Some(ContainerChecks.requireToken("Ollama embedding model", model))
    this
  }

  /** Adds extra models to pull once on `start()` (in addition to chat and embedding models). */
  def withModels(models: String*): this.type = {
    extraModels = extraModels ++ models.map(m => ContainerChecks.requireToken("Ollama model", m))
    this
  }

  /**
   * Enables cross-run model caching in the named Docker volume mounted at `/root/.ollama`.
   *
   * Subsequent runs inspect `GET /api/tags` and skip `ollama pull` for models already present in the volume.
   */
  def withModelCacheVolume(volumeName: String): this.type = {
    cacheVolume = Some(ContainerChecks.requireToken("Docker cache volume", volumeName))
    this
  }

  /** Disables the named Docker volume cache so models are pulled into container-local storage only. */
  def withoutModelCache(): this.type = {
    cacheVolume = None
    this
  }

  /** The configured chat model, if any (Scala API). */
  def chatModel: Option[String] = chatModelName

  /** The configured chat model, or `null` when unset (Java / Spring Boot `@ServiceConnection` API). */
  def getModel(): String = chatModelName.orNull

  /** The configured embedding model, if any. */
  def embeddingModel: Option[String] = embeddingModelName

  /** The named cache volume, if caching is enabled. */
  def modelCacheVolume: Option[String] = cacheVolume

  /** All distinct models configured to be pulled on `start()`. */
  def configuredModels: Seq[String] =
    (chatModelName.toSeq ++ embeddingModelName.toSeq ++ extraModels).distinct

  override def configure(): Unit = {
    super.configure()
    if (!cacheApplied) {
      cacheVolume.foreach { volume =>
        withCreateContainerCmdModifier { cmd =>
          val hostConfig = cmd.getHostConfig
          val existing =
            Option(hostConfig.getBinds).map(_.toSeq).getOrElse(Seq.empty)
          if (!existing.exists(_.getPath == "/root/.ollama")) {
            val updated = existing :+ new Bind(volume, new Volume("/root/.ollama"))
            hostConfig.withBinds(updated.asJava)
          }
        }
      }
      cacheApplied = true
    }
  }

  override def start(): Unit =
    // Guard against redundant starts when a container is reused across tests.
    if (!isRunning) super.start()

  override def containerIsStarted(containerInfo: InspectContainerResponse): Unit = {
    super.containerIsStarted(containerInfo)
    val models = configuredModels
    if (models.nonEmpty) {
      val tagsJson = fetchTagsJson().getOrElse("")
      models.foreach { model =>
        if (OllamaModelCache.isModelPresent(tagsJson, model)) {
          logger.info(s"Ollama model '$model' is already cached; skipping pull")
        } else {
          logger.info(s"Pulling Ollama model '$model'...")
          pullModel(model).fold(
            err => throw new IllegalStateException(err.message),
            _ => logger.info(s"Pulled Ollama model '$model'")
          )
        }
      }
    }
  }

  /**
   * Pulls `model` into this running container using `ollama pull`.
   *
   * Returns a `Left` if the container is not running, the model name is blank, the command exits non-zero, or an I/O
   * error / interruption occurs (preserving the thread's interrupt flag).
   */
  def pullModel(model: String): Result[Unit] =
    if (!isRunning) {
      Left(
        org.llm4s.error.ConfigurationError(
          "OllamaLlm4sContainer is not running. Call start() before pulling a model."
        )
      )
    } else {
      val runner = new OllamaModelCache.PullRunner {
        override def exec(command: Seq[String]): OllamaModelCache.ExecOutcome = {
          val res = execInContainer(command*)
          OllamaModelCache.ExecOutcome(res.getExitCode, res.getStdout, res.getStderr)
        }
      }
      OllamaModelCache.pull(model, runner)
    }

  /**
   * HTTP base URL pointing at the container's mapped Ollama port (e.g. `http://localhost:49152`).
   *
   * Throws `IllegalStateException` if the container is not running.
   */
  def baseUrl: String = {
    ContainerChecks.requireRunning("OllamaLlm4sContainer", isRunning)
    getEndpoint
  }

  /**
   * Typed `OllamaConfig` pointing at this container for `model`.
   *
   * Throws `IllegalStateException` if the container is not running or if `model` is blank.
   */
  def ollamaConfig(model: String): OllamaConfig = {
    val valid = ContainerChecks.requireToken("Ollama chat model", model)
    OllamaConfig(ModelName(valid), BaseUrl(baseUrl))
  }

  /**
   * Typed `OllamaConfig` pointing at this container using the configured chat model (default
   * [[Llm4sContainerDefaults.OllamaDefaultChatModel]]).
   *
   * Throws `IllegalStateException` if the container is not running or if no chat model was configured.
   */
  def ollamaConfig: OllamaConfig = {
    val model = chatModelName.getOrElse(
      throw new IllegalStateException(
        "No chat model configured on OllamaLlm4sContainer. Call withChatModel(name) or pass a model to ollamaConfig(name)."
      )
    )
    ollamaConfig(model)
  }

  /**
   * `ProviderConfig` pointing at this container for the configured chat model.
   *
   * Convenience alias for [[ollamaConfig]] matching the generic llm4s provider API.
   */
  def providerConfig: ProviderConfig = ollamaConfig

  /**
   * `ProviderConfig` pointing at this container for `model`.
   */
  def providerConfig(model: String): ProviderConfig = ollamaConfig(model)

  /**
   * `EmbeddingProviderConfig` pointing at this container for `model`.
   *
   * Throws `IllegalStateException` if the container is not running or if `model` is blank.
   */
  def embeddingConfig(model: String): EmbeddingProviderConfig = {
    val valid = ContainerChecks.requireToken("Ollama embedding model", model)
    EmbeddingProviderConfig(
      providerId = OllamaEmbeddingProvider.id,
      baseUrl = BaseUrl(baseUrl),
      model = ModelName(valid),
      apiKey = None
    )
  }

  /**
   * `EmbeddingProviderConfig` pointing at this container for the configured embedding model, or
   * [[Llm4sContainerDefaults.OllamaDefaultEmbeddingModel]] if none was explicitly set.
   *
   * Throws `IllegalStateException` if the container is not running.
   */
  def embeddingConfig: EmbeddingProviderConfig =
    embeddingConfig(embeddingModelName.getOrElse(Llm4sContainerDefaults.OllamaDefaultEmbeddingModel))

  /** Queries `GET /api/tags` on the running container; returns `None` on transient read failure. */
  private def fetchTagsJson(): Option[String] = {
    given Using.Releasable[HttpURLConnection] = _.disconnect()
    Try {
      val conn = URI.create(s"$getEndpoint/api/tags").toURL.openConnection().asInstanceOf[HttpURLConnection]
      conn.setConnectTimeout(5000)
      conn.setReadTimeout(5000)
      conn.setRequestMethod("GET")
      Using.resource(conn) { c =>
        if (c.getResponseCode == 200)
          Using.resource(Source.fromInputStream(c.getInputStream, "UTF-8"))(_.mkString)
        else ""
      }
    }.toOption
  }
}

@Experimental
object OllamaLlm4sContainer {

  /** Creates a container with [[Llm4sContainerDefaults.OllamaImage]] and [[Llm4sContainerDefaults.OllamaDefaultChatModel]]. */
  def apply(): OllamaLlm4sContainer = new OllamaLlm4sContainer()

  /** Creates a container using the given Docker image name or tag. */
  def apply(image: String): OllamaLlm4sContainer = new OllamaLlm4sContainer(image)

  /** Creates a container using a pre-parsed `DockerImageName`. */
  def apply(image: DockerImageName): OllamaLlm4sContainer = new OllamaLlm4sContainer(image)

  /** Java-friendly factory using the default image and chat model. */
  def defaultContainer(): OllamaLlm4sContainer = new OllamaLlm4sContainer()
}
