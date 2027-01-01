package org.llm4s.testcontainers

import org.llm4s.annotation.Experimental
import org.llm4s.vectorstore.QdrantVectorStore
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.qdrant.QdrantContainer
import org.testcontainers.utility.DockerImageName

/**
 * Testcontainers wrapper for Qdrant, returning a typed [[QdrantVectorStore.Config]] pointing at the container's mapped
 * HTTP port.
 *
 * Uses the same image tag as `.github/workflows/ci.yml` (`qdrant/qdrant:v1.13.0`).
 *
 * @param image Docker image name (defaults to [[Llm4sContainerDefaults.QdrantImage]]).
 */
@Experimental
class QdrantLlm4sContainer(val configuredImage: DockerImageName) extends QdrantContainer(configuredImage) {

  /** Secondary constructor accepting a raw image string, validated before parsing. */
  def this(imageName: String) =
    this(ContainerChecks.parseImage(imageName, Llm4sContainerDefaults.QdrantRepository))

  /** Zero-argument constructor using [[Llm4sContainerDefaults.QdrantImage]]. */
  def this() = this(Llm4sContainerDefaults.QdrantImage)

  setWaitStrategy(
    Wait
      .forHttp("/readyz")
      .forPort(Llm4sContainerDefaults.QdrantHttpPort)
      .forStatusCode(200)
  )

  override def start(): Unit =
    if (!isRunning) super.start()

  /** Mapped HTTP port for Qdrant's REST API (throws [[IllegalStateException]] if not running). */
  def port: Int = {
    ContainerChecks.requireRunning("QdrantLlm4sContainer", isRunning)
    getMappedPort(Llm4sContainerDefaults.QdrantHttpPort)
  }

  /** HTTP base URL pointing at this running container (e.g. `http://localhost:49153`). */
  def baseUrl: String = {
    ContainerChecks.requireRunning("QdrantLlm4sContainer", isRunning)
    s"http://$getHost:$port"
  }

  /**
   * [[QdrantVectorStore.Config]] pointing at this running container for `collectionName`.
   *
   * Throws [[IllegalStateException]] if the container is not running or [[IllegalArgumentException]] if
   * `collectionName` is blank.
   */
  def config(collectionName: String): QdrantVectorStore.Config = {
    val validCollection = ContainerChecks.requireNonBlank("collectionName", collectionName)
    QdrantVectorStore.Config(
      host = getHost,
      port = port,
      collectionName = validCollection,
      apiKey = None,
      https = false
    )
  }

  /** [[QdrantVectorStore.Config]] pointing at this running container with the default `"vectors"` collection name. */
  def config: QdrantVectorStore.Config = config("vectors")
}

@Experimental
object QdrantLlm4sContainer {

  /** Creates a container with [[Llm4sContainerDefaults.QdrantImage]]. */
  def apply(): QdrantLlm4sContainer = new QdrantLlm4sContainer()

  /** Creates a container using the given Docker image name or tag. */
  def apply(image: String): QdrantLlm4sContainer = new QdrantLlm4sContainer(image)

  /** Creates a container using a pre-parsed [[DockerImageName]]. */
  def apply(image: DockerImageName): QdrantLlm4sContainer = new QdrantLlm4sContainer(image)

  /** Java-friendly factory using the default Qdrant image. */
  def defaultContainer(): QdrantLlm4sContainer = new QdrantLlm4sContainer()
}
