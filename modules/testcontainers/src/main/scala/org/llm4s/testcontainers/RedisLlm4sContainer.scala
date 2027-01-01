package org.llm4s.testcontainers

import org.llm4s.annotation.Experimental
import org.llm4s.vectorstore.redis.RedisConfig
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.{ AbstractWaitStrategy, Wait }
import org.testcontainers.utility.DockerImageName

import java.time.Duration
import scala.util.Try

/**
 * Testcontainers wrapper for Redis Stack (with the Redis Query Engine) or Valkey (with `valkey-search`), returning a
 * typed [[RedisConfig]] pointing at the container's mapped port.
 *
 * Uses the same images and ping health checks as `.github/workflows/ci.yml`:
 *   - Redis Stack: `redis/redis-stack-server:7.4.0-v8` (`redis-cli ping`)
 *   - Valkey: `valkey/valkey-bundle:9.0.6` (`valkey-cli ping`) via [[RedisLlm4sContainer.valkey]]
 *
 * @param image    Docker image name.
 * @param pingCli  CLI binary inside the container used to verify readiness (`redis-cli` or `valkey-cli`).
 */
@Experimental
class RedisLlm4sContainer(val configuredImage: DockerImageName, val pingCli: String)
    extends GenericContainer[RedisLlm4sContainer](configuredImage) {

  /** Secondary constructor accepting a raw image string and ping CLI binary. */
  def this(imageName: String, pingCli: String) =
    this(
      DockerImageName.parse(ContainerChecks.requireToken("Docker image", imageName)),
      ContainerChecks.requireToken("ping CLI", pingCli)
    )

  /** Secondary constructor accepting a raw image string and using `redis-cli` for readiness checks. */
  def this(imageName: String) = this(imageName, "redis-cli")

  /** Zero-argument constructor using [[Llm4sContainerDefaults.RedisStackImage]]. */
  def this() = this(Llm4sContainerDefaults.RedisStackImage, "redis-cli")

  withExposedPorts(Llm4sContainerDefaults.RedisPort)
  setWaitStrategy(RedisLlm4sContainer.pingWaitStrategy(pingCli, Duration.ofSeconds(60)))

  override def start(): Unit =
    if (!isRunning) super.start()

  /** Mapped host port for Redis / Valkey (throws [[IllegalStateException]] if not running). */
  def port: Int = {
    ContainerChecks.requireRunning("RedisLlm4sContainer", isRunning)
    getMappedPort(Llm4sContainerDefaults.RedisPort)
  }

  /** Connection URI (`redis://<host>:<port>`) pointing at this running container. */
  def uri: String = {
    ContainerChecks.requireRunning("RedisLlm4sContainer", isRunning)
    s"redis://$getHost:$port"
  }

  /**
   * [[RedisConfig]] pointing at this running container for `index`.
   *
   * Throws [[IllegalStateException]] if the container is not running or [[IllegalArgumentException]] if `index` is
   * blank.
   */
  def config(index: String): RedisConfig = {
    val validIndex = ContainerChecks.requireToken("Redis index", index)
    RedisConfig(host = getHost, port = port, index = validIndex)
  }

  /** [[RedisConfig]] pointing at this running container with [[RedisConfig.DefaultIndex]]. */
  def config: RedisConfig = config(RedisConfig.DefaultIndex)
}

@Experimental
object RedisLlm4sContainer {

  /** Creates a Redis Stack container with [[Llm4sContainerDefaults.RedisStackImage]]. */
  def apply(): RedisLlm4sContainer = new RedisLlm4sContainer()

  /** Creates a Redis container using the given Docker image name or tag. */
  def apply(image: String): RedisLlm4sContainer = new RedisLlm4sContainer(image)

  /** Creates a Redis container using a pre-parsed [[DockerImageName]]. */
  def apply(image: DockerImageName): RedisLlm4sContainer = new RedisLlm4sContainer(image, "redis-cli")

  /** Creates a Valkey container (with `valkey-search`) using [[Llm4sContainerDefaults.ValkeyImage]]. */
  def valkey(): RedisLlm4sContainer = new RedisLlm4sContainer(Llm4sContainerDefaults.ValkeyImage, "valkey-cli")

  /** Creates a Valkey container using the given Docker image name or tag. */
  def valkey(image: String): RedisLlm4sContainer = new RedisLlm4sContainer(image, "valkey-cli")

  /** Java-friendly factory using the default Redis Stack image. */
  def defaultContainer(): RedisLlm4sContainer = new RedisLlm4sContainer()

  /**
   * Wait strategy that first waits for the mapped port to accept TCP connections and then polls `<pingCli> ping` until
   * it returns `PONG`, matching the CI health checks in `.github/workflows/ci.yml`.
   */
  private[testcontainers] def pingWaitStrategy(pingCli: String, timeout: Duration): AbstractWaitStrategy =
    new AbstractWaitStrategy {
      withStartupTimeout(timeout)

      override protected def waitUntilReady(): Unit = {
        Wait.forListeningPort().withStartupTimeout(startupTimeout).waitUntilReady(waitStrategyTarget)
        val deadline = System.nanoTime() + startupTimeout.toNanos
        var ready    = false
        while (!ready && System.nanoTime() < deadline) {
          val ok = Try {
            val res = waitStrategyTarget.execInContainer(pingCli, "ping")
            res.getExitCode == 0 && res.getStdout.trim.equalsIgnoreCase("PONG")
          }.getOrElse(false)
          if (ok) ready = true
          else Thread.sleep(200L)
        }
        if (!ready)
          throw new IllegalStateException(
            s"Timed out waiting for '$pingCli ping' to return PONG within ${startupTimeout.toSeconds}s"
          )
      }
    }
}
