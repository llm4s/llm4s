package org.llm4s.agent.service

import com.typesafe.config.ConfigFactory
import org.llm4s.config.SchedulerConfigLoader
import org.llm4s.error.ConfigurationError
import org.llm4s.testutil.TestTimeLimit
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import pureconfig.ConfigSource

import scala.concurrent.duration.*

class SchedulerSettingsSpec extends AnyFlatSpec with TestTimeLimit with Matchers with EitherValues {

  private def load(setting: String) =
    SchedulerConfigLoader.load(
      ConfigFactory
        .parseString(s"${SchedulerConfigLoader.Path}.$setting")
        .withFallback(ConfigFactory.defaultReference())
    )

  "SchedulerConfigLoader" should "read the scheduler defaults from both configuration sources" in {
    SchedulerConfigLoader.load(ConfigSource.default).value shouldBe SchedulerSettings.default
    SchedulerConfigLoader.load(ConfigFactory.defaultReference()).value shouldBe SchedulerSettings.default
  }

  it should "override each setting independently and retain the other defaults" in {
    val defaults = SchedulerSettings.default
    load("tickInterval = 5 seconds").value shouldBe defaults.withTickInterval(5.seconds)
    load("batchSize = 8").value shouldBe defaults.withBatchSize(8)
    load("redriveAfter = 45 seconds").value shouldBe defaults.withRedriveAfter(45.seconds)
    load("firingLifetime = 2 days").value shouldBe defaults.withFiringLifetime(2.days)
    load("maxSchedulesPerTenant = 12").value shouldBe defaults.withMaxSchedulesPerTenant(12)
    load("minInterval = 2 minutes").value shouldBe defaults.withMinInterval(2.minutes)
    load("deleteTimeout = 10 seconds").value shouldBe defaults.withDeleteTimeout(10.seconds)
  }

  it should "report invalid settings at the scheduler path" in {
    val error = load("batchSize = 0").left.value
    error shouldBe a[ConfigurationError]
    error.message should include("llm4s.agent.scheduler")
    error.message should include("batchSize")
  }

  it should "name the full path of a malformed duration or missing key" in {
    val malformed = load("tickInterval = soon").left.value
    malformed shouldBe a[ConfigurationError]
    malformed.message should include("llm4s.agent.scheduler.tickInterval")

    val incomplete = ConfigFactory.parseString("llm4s.agent.scheduler { tickInterval = 1 second }")
    val missing    = SchedulerConfigLoader.load(incomplete).left.value
    missing shouldBe a[ConfigurationError]
    missing.message should include("llm4s.agent.scheduler.batchSize")
  }
}
