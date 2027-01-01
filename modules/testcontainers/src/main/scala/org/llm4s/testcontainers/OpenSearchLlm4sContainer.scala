package org.llm4s.testcontainers

import org.llm4s.annotation.Experimental
import org.llm4s.vectorstore.opensearch.OpenSearchConfig
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName

/**
 * Testcontainers wrapper for a single-node OpenSearch cluster with the k-NN plugin, security plugin disabled and a small
 * JVM heap, matching `.github/workflows/ci.yml` (`opensearchproject/opensearch:2.19.1`,
 * `OPENSEARCH_JAVA_OPTS=-Xms512m -Xmx512m`).
 *
 * Returns a typed [[OpenSearchConfig]] pointing at the container's mapped HTTP port.
 *
 * @param image Docker image name (defaults to [[Llm4sContainerDefaults.OpenSearchImage]]).
 */
@Experimental
class OpenSearchLlm4sContainer(val configuredImage: DockerImageName)
    extends GenericContainer[OpenSearchLlm4sContainer](configuredImage) {

  /** Secondary constructor accepting a raw image string, validated before parsing. */
  def this(imageName: String) =
    this(DockerImageName.parse(ContainerChecks.requireToken("Docker image", imageName)))

  /** Zero-argument constructor using [[Llm4sContainerDefaults.OpenSearchImage]]. */
  def this() = this(Llm4sContainerDefaults.OpenSearchImage)

  withExposedPorts(Llm4sContainerDefaults.OpenSearchPort)
  withEnv("discovery.type", "single-node")
  withEnv("DISABLE_SECURITY_PLUGIN", "true")
  withEnv("DISABLE_INSTALL_DEMO_CONFIG", "true")
  withEnv("OPENSEARCH_JAVA_OPTS", Llm4sContainerDefaults.OpenSearchJavaOpts)
  setWaitStrategy(
    Wait
      .forHttp("/_cluster/health")
      .forPort(Llm4sContainerDefaults.OpenSearchPort)
      .forStatusCode(200)
  )

  override def start(): Unit =
    if (!isRunning) super.start()

  /** Mapped HTTP port for OpenSearch's REST API (throws [[IllegalStateException]] if not running). */
  def port: Int = {
    ContainerChecks.requireRunning("OpenSearchLlm4sContainer", isRunning)
    getMappedPort(Llm4sContainerDefaults.OpenSearchPort)
  }

  /** HTTP base URL pointing at this running container (e.g. `http://localhost:49155`). */
  def baseUrl: String = {
    ContainerChecks.requireRunning("OpenSearchLlm4sContainer", isRunning)
    s"http://$getHost:$port"
  }

  /**
   * [[OpenSearchConfig]] pointing at this running container for `index`.
   *
   * Throws [[IllegalStateException]] if the container is not running or [[IllegalArgumentException]] if `index` is
   * blank.
   */
  def config(index: String): OpenSearchConfig = {
    val validIndex = ContainerChecks.requireToken("OpenSearch index", index)
    OpenSearchConfig(baseUrl = baseUrl, index = validIndex)
  }

  /** [[OpenSearchConfig]] pointing at this running container with [[OpenSearchConfig.DefaultIndex]]. */
  def config: OpenSearchConfig = config(OpenSearchConfig.DefaultIndex)
}

@Experimental
object OpenSearchLlm4sContainer {

  /** Creates a container with [[Llm4sContainerDefaults.OpenSearchImage]]. */
  def apply(): OpenSearchLlm4sContainer = new OpenSearchLlm4sContainer()

  /** Creates a container using the given Docker image name or tag. */
  def apply(image: String): OpenSearchLlm4sContainer = new OpenSearchLlm4sContainer(image)

  /** Creates a container using a pre-parsed [[DockerImageName]]. */
  def apply(image: DockerImageName): OpenSearchLlm4sContainer = new OpenSearchLlm4sContainer(image)

  /** Java-friendly factory using the default OpenSearch image. */
  def defaultContainer(): OpenSearchLlm4sContainer = new OpenSearchLlm4sContainer()
}
