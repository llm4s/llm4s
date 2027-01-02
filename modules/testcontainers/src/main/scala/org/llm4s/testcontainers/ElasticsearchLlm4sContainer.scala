package org.llm4s.testcontainers

import org.llm4s.annotation.Experimental
import org.llm4s.vectorstore.elasticsearch.ElasticsearchConfig
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.elasticsearch.ElasticsearchContainer
import org.testcontainers.utility.DockerImageName

import java.time.Duration

/**
 * Testcontainers wrapper for a single-node Elasticsearch cluster with security disabled and a small JVM heap, matching
 * `.github/workflows/ci.yml` (`docker.elastic.co/elasticsearch/elasticsearch:8.15.3`, `ES_JAVA_OPTS=-Xms512m -Xmx512m`).
 *
 * Returns a typed `ElasticsearchConfig` pointing at the container's mapped HTTP port.
 *
 * @param configuredImage Docker image name (defaults to [[Llm4sContainerDefaults.ElasticsearchImage]]).
 */
@Experimental
class ElasticsearchLlm4sContainer(val configuredImage: DockerImageName)
    extends ElasticsearchContainer(configuredImage) {

  /** Secondary constructor accepting a raw image string, validated before parsing. */
  def this(imageName: String) =
    this(ContainerChecks.parseImage(imageName, Llm4sContainerDefaults.ElasticsearchRepository))

  /** Zero-argument constructor using [[Llm4sContainerDefaults.ElasticsearchImage]]. */
  def this() = this(Llm4sContainerDefaults.ElasticsearchImage)

  withEnv("discovery.type", "single-node")
  withEnv("xpack.security.enabled", "false")
  withEnv("ES_JAVA_OPTS", Llm4sContainerDefaults.ElasticsearchJavaOpts)
  setWaitStrategy(
    Wait
      .forHttp("/_cluster/health")
      .forPort(Llm4sContainerDefaults.ElasticsearchPort)
      .forStatusCode(200)
      .withStartupTimeout(Duration.ofMinutes(3))
  )

  override def start(): Unit =
    if (!isRunning) super.start()

  /** Mapped HTTP port for Elasticsearch's REST API (throws `IllegalStateException` if not running). */
  def port: Int = {
    ContainerChecks.requireRunning("ElasticsearchLlm4sContainer", isRunning)
    getMappedPort(Llm4sContainerDefaults.ElasticsearchPort)
  }

  /** HTTP base URL pointing at this running container (e.g. `http://localhost:49154`). */
  def baseUrl: String = {
    ContainerChecks.requireRunning("ElasticsearchLlm4sContainer", isRunning)
    s"http://$getHttpHostAddress"
  }

  /**
   * `ElasticsearchConfig` pointing at this running container for `index`.
   *
   * Throws `IllegalStateException` if the container is not running or `IllegalArgumentException` if `index` is
   * blank.
   */
  def config(index: String): ElasticsearchConfig = {
    val validIndex = ContainerChecks.requireToken("Elasticsearch index", index)
    ElasticsearchConfig(baseUrl = baseUrl, index = validIndex)
  }

  /** `ElasticsearchConfig` pointing at this running container with `ElasticsearchConfig.DefaultIndex`. */
  def config: ElasticsearchConfig = config(ElasticsearchConfig.DefaultIndex)
}

@Experimental
object ElasticsearchLlm4sContainer {

  /** Creates a container with [[Llm4sContainerDefaults.ElasticsearchImage]]. */
  def apply(): ElasticsearchLlm4sContainer = new ElasticsearchLlm4sContainer()

  /** Creates a container using the given Docker image name or tag. */
  def apply(image: String): ElasticsearchLlm4sContainer = new ElasticsearchLlm4sContainer(image)

  /** Creates a container using a pre-parsed `DockerImageName`. */
  def apply(image: DockerImageName): ElasticsearchLlm4sContainer = new ElasticsearchLlm4sContainer(image)

  /** Java-friendly factory using the default Elasticsearch image. */
  def defaultContainer(): ElasticsearchLlm4sContainer = new ElasticsearchLlm4sContainer()
}
