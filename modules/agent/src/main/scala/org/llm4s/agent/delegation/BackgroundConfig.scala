package org.llm4s.agent.delegation

import org.llm4s.annotation.Experimental
import org.llm4s.error.ValidationError
import org.llm4s.types.Result

import scala.concurrent.duration.*

/** Bounds and future lifecycle settings for background subagents (design 4.63). */
@Experimental
final case class BackgroundConfig private (
  maxBackgroundTasks: Int,
  maxLifetime: FiniteDuration,
  maxWait: FiniteDuration,
  resultTtl: FiniteDuration,
  notifyParent: Boolean
):
  def withMaxBackgroundTasks(n: Int): BackgroundConfig     = copy(maxBackgroundTasks = n)
  def withMaxLifetime(d: FiniteDuration): BackgroundConfig = copy(maxLifetime = d)
  def withMaxWait(d: FiniteDuration): BackgroundConfig     = copy(maxWait = d)
  def withResultTtl(d: FiniteDuration): BackgroundConfig   = copy(resultTtl = d)
  def withNotifyParent(enabled: Boolean): BackgroundConfig = copy(notifyParent = enabled)

  private[agent] def validated: Result[BackgroundConfig] =
    val numeric = Option.when(maxBackgroundTasks < 1)(s"maxBackgroundTasks must be positive, was $maxBackgroundTasks")
    val durations = Vector("maxLifetime" -> maxLifetime, "maxWait" -> maxWait, "resultTtl" -> resultTtl).collect {
      case (name, d) if d <= Duration.Zero => s"$name must be positive, was $d"
    }
    (numeric.toVector ++ durations).toList match
      case Nil      => Right(this)
      case problems => Left(ValidationError("background", problems))

@Experimental
object BackgroundConfig:
  def apply(
    maxBackgroundTasks: Int = 8,
    maxLifetime: FiniteDuration = 1.hour,
    maxWait: FiniteDuration = 60.seconds,
    resultTtl: FiniteDuration = 24.hours,
    notifyParent: Boolean = false
  ): BackgroundConfig =
    new BackgroundConfig(maxBackgroundTasks, maxLifetime, maxWait, resultTtl, notifyParent)

  val default: BackgroundConfig = BackgroundConfig()
