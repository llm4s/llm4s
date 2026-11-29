package org.llm4s.workspace

import scala.concurrent.duration._

/**
 * How [[ContainerisedWorkspace]] starts its container, beyond the sandbox: how long it waits for the runner, the
 * container's resource limits, the user its runner runs as, and where its port is published (#3063, #3064).
 *
 * Built with `ContainerOptions()` and its `with*` setters; new options are added with defaults.
 *
 * @param startupTimeout  how long [[ContainerisedWorkspace.start]] waits for the runner to accept a connection once
 *                        `docker run` has returned, before it gives up, removes the container and reports why, with
 *                        the container's logs. A first run of an image whose JVM is slow to start may need more
 * @param memoryBytes     the container's memory limit (`docker run --memory`, with `--memory-swap` the same, so it
 *                        has no swap beyond it): the runner and every command together. At least 6 MiB, Docker's
 *                        least. `None`, the default, is Docker's: no limit
 * @param pidsLimit       the most processes and threads the container holds at once (`--pids-limit`), the runner's
 *                        JVM threads among them, so allow it a few hundred. `None` is no limit
 * @param cpus            the CPUs the container may use (`--cpus`, fractional). `None` is no limit
 * @param runAsUser       the uid the runner, and so every command, runs as. `None`, the default: the owner of the
 *                        mounted workspace directory, so on a Linux host the files a command makes are the host
 *                        user's; or, when that is root (a Docker Desktop mount, a root-owned directory), uid 1001. The
 *                        runner never runs as root unless this says `0`, which only rootless Docker needs (its
 *                        container root is the host user). The image's entry point starts as root with only the
 *                        capabilities it needs to set the container up, and drops them all before the runner starts
 * @param runAsGroup      the gid the runner runs as; `None` is the workspace directory's group, or the uid's own
 * @param publishAddress  the Docker host's address the runner's port is published on: `127.0.0.1`, the default, so
 *                        nothing beyond the Docker host can reach it (#3046). A remote `DOCKER_HOST` needs an address
 *                        this client can reach; the token still guards every handshake, but the connection is plain
 *                        `ws://`, so use a network you trust
 * @param connectHost     the host this client connects to; `None` is `publishAddress`, or `127.0.0.1` when that is a
 *                        wildcard (`0.0.0.0`, `::`). A remote `DOCKER_HOST`'s own name, or `host.docker.internal`
 */
final case class ContainerOptions private (
  startupTimeout: FiniteDuration,
  memoryBytes: Option[Long],
  pidsLimit: Option[Int],
  cpus: Option[Double],
  runAsUser: Option[Int],
  runAsGroup: Option[Int],
  publishAddress: String,
  connectHost: Option[String]
) {
  def withStartupTimeout(timeout: FiniteDuration): ContainerOptions = copy(startupTimeout = timeout)
  def withMemoryBytes(bytes: Long): ContainerOptions                = copy(memoryBytes = Some(bytes))
  def withMemoryBytes(bytes: Option[Long]): ContainerOptions        = copy(memoryBytes = bytes)
  def withPidsLimit(limit: Int): ContainerOptions                   = copy(pidsLimit = Some(limit))
  def withPidsLimit(limit: Option[Int]): ContainerOptions           = copy(pidsLimit = limit)
  def withCpus(cpus: Double): ContainerOptions                      = copy(cpus = Some(cpus))
  def withCpus(cpus: Option[Double]): ContainerOptions              = copy(cpus = cpus)
  def withRunAsUser(uid: Int): ContainerOptions                     = copy(runAsUser = Some(uid))
  def withRunAsUser(uid: Option[Int]): ContainerOptions             = copy(runAsUser = uid)
  def withRunAsGroup(gid: Int): ContainerOptions                    = copy(runAsGroup = Some(gid))
  def withRunAsGroup(gid: Option[Int]): ContainerOptions            = copy(runAsGroup = gid)
  def withPublishAddress(address: String): ContainerOptions         = copy(publishAddress = address)
  def withConnectHost(host: String): ContainerOptions               = copy(connectHost = Some(host))
  def withConnectHost(host: Option[String]): ContainerOptions       = copy(connectHost = host)

  /** The host this client connects to: [[connectHost]], else [[publishAddress]] unless that is a wildcard. */
  private[workspace] def effectiveConnectHost: String =
    connectHost.getOrElse(if (ContainerOptions.Wildcards.contains(publishAddress)) "127.0.0.1" else publishAddress)

  /** These options' `docker run` arguments, or why one is out of range. */
  private[workspace] def validated: Either[String, Unit] = {
    def check(ok: Boolean, msg: => String): Either[String, Unit] = if (ok) Right(()) else Left(msg)
    for {
      _ <- check(startupTimeout > Duration.Zero, "startupTimeout must be positive")
      _ <- check(
        memoryBytes.forall(_ >= ContainerOptions.MinMemoryBytes),
        s"memoryBytes must be at least ${ContainerOptions.MinMemoryBytes} (6 MiB, Docker's least)"
      )
      _ <- check(pidsLimit.forall(_ > 0), "pidsLimit must be positive")
      _ <- check(cpus.forall(c => c > 0 && !c.isInfinite && !c.isNaN), "cpus must be positive")
      _ <- check(runAsUser.forall(_ >= 0), "runAsUser must not be negative")
      _ <- check(runAsGroup.forall(_ >= 0), "runAsGroup must not be negative")
      _ <- check(
        publishAddress.nonEmpty && publishAddress.forall(c => !c.isWhitespace && c != ',' && c != '/'),
        s"publishAddress '$publishAddress' is not an address"
      )
      _ <- check(
        connectHost.forall(h => h.nonEmpty && h.forall(c => !c.isWhitespace && c != '/' && c != '@')),
        s"connectHost '${connectHost.getOrElse("")}' is not a host name"
      )
    } yield ()
  }

  /** The `docker run` arguments of the limits, in a fixed order. */
  private[workspace] def limitArgs: Seq[String] =
    memoryBytes.toSeq.flatMap(b => Seq("--memory", b.toString, "--memory-swap", b.toString)) ++
      pidsLimit.toSeq.flatMap(p => Seq("--pids-limit", p.toString)) ++
      cpus.toSeq.flatMap(c => Seq("--cpus", java.math.BigDecimal.valueOf(c).stripTrailingZeros().toPlainString))
}

object ContainerOptions {

  /** How long [[ContainerisedWorkspace.start]] waits for the runner by default. */
  val DefaultStartupTimeout: FiniteDuration = 30.seconds

  /** Docker's least memory limit, 6 MiB. */
  val MinMemoryBytes: Long = 6L * 1024 * 1024

  private val Wildcards = Set("0.0.0.0", "::", "[::]")

  /** The defaults: a 30-second startup wait, no resource limits, the workspace owner's uid, and the loopback. */
  def apply(
    startupTimeout: FiniteDuration = DefaultStartupTimeout,
    memoryBytes: Option[Long] = None,
    pidsLimit: Option[Int] = None,
    cpus: Option[Double] = None,
    runAsUser: Option[Int] = None,
    runAsGroup: Option[Int] = None,
    publishAddress: String = "127.0.0.1",
    connectHost: Option[String] = None
  ): ContainerOptions =
    new ContainerOptions(
      startupTimeout,
      memoryBytes,
      pidsLimit,
      cpus,
      runAsUser,
      runAsGroup,
      publishAddress,
      connectHost
    )
}
