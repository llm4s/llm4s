// scalafix:off DisableSyntax.NoPureConfigDefault
package org.llm4s.config

import com.typesafe.config.Config
import org.llm4s.agent.service.SchedulerSettings
import org.llm4s.annotation.Experimental
import org.llm4s.error.{ ConfigurationError, LLMError }
import org.llm4s.types.Result
import pureconfig.ConfigSource

import scala.concurrent.duration.FiniteDuration
import scala.jdk.DurationConverters.*
import scala.util.Try

/** Loads the scheduler's operating settings from `llm4s.agent.scheduler`. Schedules themselves live in the store. */
@Experimental
object SchedulerConfigLoader:

  val Path: String = "llm4s.agent.scheduler"

  /** Reads system properties, application.conf and the reference.conf defaults. */
  def load(): Result[SchedulerSettings] = load(ConfigSource.default)

  /** Reads the application's config, including the reference.conf defaults. */
  def load(config: Config): Result[SchedulerSettings] = load(ConfigSource.fromConfig(config))

  private[llm4s] def load(source: ConfigSource): Result[SchedulerSettings] =
    for
      c <- source
        .at(Path)
        .load[Config]
        .left
        .map(failures => ConfigurationError(s"Failed to read $Path: ${failures.prettyPrint()}", List(Path)))
      tickInterval          <- duration(c, "tickInterval")
      batchSize             <- field("batchSize")(c.getInt("batchSize"))
      redriveAfter          <- duration(c, "redriveAfter")
      firingLifetime        <- duration(c, "firingLifetime")
      maxSchedulesPerTenant <- field("maxSchedulesPerTenant")(c.getInt("maxSchedulesPerTenant"))
      minInterval           <- duration(c, "minInterval")
      deleteTimeout         <- duration(c, "deleteTimeout")
      settings <- SchedulerSettings
        .of(tickInterval, batchSize, redriveAfter, firingLifetime, maxSchedulesPerTenant, minInterval, deleteTimeout)
        .left
        .map(e => ConfigurationError(s"Invalid $Path: ${e.message}", List(Path)))
    yield settings

  private def duration(c: Config, name: String): Result[FiniteDuration] = field(name)(c.getDuration(name).toScala)

  /** `read`, a missing or mistyped key becoming a `ConfigurationError` naming it. */
  private def field[A](name: String)(read: => A): Result[A] =
    Try(read).toEither.left.map[LLMError](e =>
      ConfigurationError(s"Invalid $Path.$name: ${e.getMessage}", List(s"$Path.$name"))
    )
