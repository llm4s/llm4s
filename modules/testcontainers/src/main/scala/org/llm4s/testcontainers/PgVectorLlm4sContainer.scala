package org.llm4s.testcontainers

import org.llm4s.annotation.Experimental
import org.llm4s.security.Secret
import org.llm4s.vectorstore.{ PgKeywordIndex, PgVectorStore }
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName

/**
 * Testcontainers wrapper for PostgreSQL with the `pgvector` extension, returning typed [[PgVectorStore.Config]] and
 * [[PgKeywordIndex.Config]] instances pointing at the container's mapped port.
 *
 * Uses the same image, database, username and password defaults as `.github/workflows/ci.yml` and
 * `modules/it/README.md` (`pgvector/pgvector:pg16`, `postgres` / `postgres`).
 *
 * @param image Docker image name (defaults to [[Llm4sContainerDefaults.PgVectorImage]]).
 */
@Experimental
class PgVectorLlm4sContainer(val configuredImage: DockerImageName)
    extends PostgreSQLContainer[PgVectorLlm4sContainer](configuredImage) {

  /** Secondary constructor accepting a raw image string, validated before parsing. */
  def this(imageName: String) =
    this(ContainerChecks.parseImage(imageName, Llm4sContainerDefaults.PgVectorRepository))

  /** Zero-argument constructor using [[Llm4sContainerDefaults.PgVectorImage]]. */
  def this() = this(Llm4sContainerDefaults.PgVectorImage)

  withDatabaseName(Llm4sContainerDefaults.PgVectorDatabase)
  withUsername(Llm4sContainerDefaults.PgVectorUser)
  withPassword(Llm4sContainerDefaults.PgVectorPassword)

  override def start(): Unit =
    if (!isRunning) super.start()

  /** Mapped host port for PostgreSQL (throws [[IllegalStateException]] if not running). */
  def port: Int = {
    ContainerChecks.requireRunning("PgVectorLlm4sContainer", isRunning)
    getMappedPort(Llm4sContainerDefaults.PgVectorPort)
  }

  /**
   * [[PgVectorStore.Config]] pointing at this running container for `tableName`.
   *
   * Throws [[IllegalStateException]] if the container is not running or [[IllegalArgumentException]] if `tableName` is
   * blank.
   */
  def config(tableName: String): PgVectorStore.Config = {
    val validTable = ContainerChecks.requireNonBlank("tableName", tableName)
    PgVectorStore.Config(
      host = getHost,
      port = port,
      database = getDatabaseName,
      user = getUsername,
      password = Secret(getPassword),
      tableName = validTable
    )
  }

  /** [[PgVectorStore.Config]] pointing at this running container with the default `"vectors"` table name. */
  def config: PgVectorStore.Config = config("vectors")

  /**
   * [[PgKeywordIndex.Config]] pointing at this running container for `tableName`.
   *
   * Throws [[IllegalStateException]] if the container is not running or [[IllegalArgumentException]] if `tableName` is
   * blank.
   */
  def keywordIndexConfig(tableName: String): PgKeywordIndex.Config = {
    val validTable = ContainerChecks.requireNonBlank("tableName", tableName)
    ContainerChecks.requireRunning("PgVectorLlm4sContainer", isRunning)
    PgKeywordIndex.Config.fromJdbc(getJdbcUrl, getUsername, Secret(getPassword), validTable)
  }

  /** [[PgKeywordIndex.Config]] pointing at this running container with the default `"vectors"` table name. */
  def keywordIndexConfig: PgKeywordIndex.Config = keywordIndexConfig("vectors")
}

@Experimental
object PgVectorLlm4sContainer {

  /** Creates a container with [[Llm4sContainerDefaults.PgVectorImage]]. */
  def apply(): PgVectorLlm4sContainer = new PgVectorLlm4sContainer()

  /** Creates a container using the given Docker image name or tag. */
  def apply(image: String): PgVectorLlm4sContainer = new PgVectorLlm4sContainer(image)

  /** Creates a container using a pre-parsed [[DockerImageName]]. */
  def apply(image: DockerImageName): PgVectorLlm4sContainer = new PgVectorLlm4sContainer(image)

  /** Java-friendly factory using the default pgvector image. */
  def defaultContainer(): PgVectorLlm4sContainer = new PgVectorLlm4sContainer()
}
