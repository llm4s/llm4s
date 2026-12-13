package org.llm4s.agent.service

import org.llm4s.agent.graph.{ RetentionPolicy, SweepPolicy }
import org.llm4s.config.WorkerConfigLoader
import org.llm4s.error.{ ConfigurationError, ValidationError }
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import pureconfig.ConfigSource

import scala.concurrent.duration.*

class WorkerSettingsSpec extends AnyFlatSpec with Matchers with EitherValues {

  "WorkerSettings" should "default to four runs, a one second poll, an hour's unrunnable bound and a 5 minute sweep" in {
    val d = WorkerSettings.default
    d.concurrency shouldBe 4
    d.pollInterval shouldBe 1.second
    d.unrunnableAfter shouldBe 1.hour
    d.drainGrace shouldBe 30.seconds
    d.exitTimeout shouldBe 10.seconds
    d.sweepEvery shouldBe Some(5.minutes)
    d.sweep shouldBe SweepPolicy.keepAll
    d.label shouldBe None
  }

  it should "refuse a concurrency below 1, a non-positive duration and a blank label" in {
    WorkerSettings.of(concurrency = 0).left.value shouldBe a[ValidationError]
    WorkerSettings.of(drainGrace = Duration.Zero).left.value shouldBe a[ValidationError]
    WorkerSettings.of(sweepEvery = Some(Duration.Zero)).left.value shouldBe a[ValidationError]
    WorkerSettings.of(label = Some(" ")).left.value shouldBe a[ValidationError]
    an[IllegalArgumentException] should be thrownBy WorkerSettings.default.withExitTimeout(Duration.Zero)
    WorkerSettings.default.withSweepEvery(None).withLabel("pod-1").label shouldBe Some("pod-1")
  }

  it should "default to a 15 second queue-depth report, a 30 second to 10 minute retry delay and 5 crashes" in {
    val d = WorkerSettings.default
    d.queueDepthEvery shouldBe 15.seconds
    d.retryDelay shouldBe 30.seconds
    d.maxRetryDelay shouldBe 10.minutes
    d.maxCrashes shouldBe 5
  }

  it should "change only its own field through the queue-depth, retry and crash setters" in {
    val d = WorkerSettings.default
    d.withQueueDepthEvery(1.minute) shouldBe WorkerSettings(queueDepthEvery = 1.minute)
    d.withRetryDelay(1.minute) shouldBe WorkerSettings(retryDelay = 1.minute)
    d.withMaxRetryDelay(1.hour) shouldBe WorkerSettings(maxRetryDelay = 1.hour)
    d.withMaxCrashes(2) shouldBe WorkerSettings(maxCrashes = 2)
  }

  it should "refuse a non-positive queue-depth or retry delay, a maxRetryDelay below retryDelay and no crashes" in {
    WorkerSettings.of(queueDepthEvery = Duration.Zero).left.value shouldBe a[ValidationError]
    WorkerSettings.of(retryDelay = Duration.Zero).left.value shouldBe a[ValidationError]
    WorkerSettings.of(maxCrashes = 0).left.value shouldBe a[ValidationError]

    val belowRetry = WorkerSettings.of(retryDelay = 1.minute, maxRetryDelay = 30.seconds).left.value
    belowRetry shouldBe a[ValidationError]
    belowRetry.message should include("maxRetryDelay")
    WorkerSettings.of(retryDelay = 1.minute, maxRetryDelay = 1.minute).value.maxRetryDelay shouldBe 1.minute

    an[IllegalArgumentException] should be thrownBy WorkerSettings.default.withQueueDepthEvery(Duration.Zero)
    an[IllegalArgumentException] should be thrownBy WorkerSettings.default.withRetryDelay(Duration.Zero)
    an[IllegalArgumentException] should be thrownBy WorkerSettings.default.withMaxCrashes(0)
    an[IllegalArgumentException] should be thrownBy WorkerSettings.default.withMaxRetryDelay(1.second)
  }

  "WorkerConfigLoader" should "load the reference defaults" in {
    WorkerConfigLoader.load(ConfigSource.default).value shouldBe WorkerSettings.default
  }

  it should "load every setting from llm4s.agent.worker" in {
    val source = ConfigSource
      .string(
        """llm4s.agent.worker {
          |  concurrency = 8
          |  pollInterval = 250 milliseconds
          |  unrunnableAfter = 2 hours
          |  drain { grace = 1 minute, exitTimeout = 5 seconds }
          |  sweep {
          |    enabled = true
          |    every = 10 minutes
          |    batchSize = 50
          |    tombstoneAge = 7 days
          |    threadAge = 90 days
          |    retention { maxAge = 30 days, maxCheckpoints = 20 }
          |  }
          |  label = "pod-1"
          |}""".stripMargin
      )
      .withFallback(ConfigSource.default)
    WorkerConfigLoader.load(source).value shouldBe WorkerSettings(
      concurrency = 8,
      pollInterval = 250.millis,
      unrunnableAfter = 2.hours,
      drainGrace = 1.minute,
      exitTimeout = 5.seconds,
      sweepEvery = Some(10.minutes),
      sweep = SweepPolicy(
        RetentionPolicy(maxAge = Some(30.days), maxCheckpoints = Some(20)),
        Some(7.days),
        50,
        threadAge = Some(90.days)
      ),
      label = Some("pod-1")
    )
  }

  it should "turn the sweep off with enabled = false" in {
    val source = ConfigSource.string("llm4s.agent.worker.sweep.enabled = false").withFallback(ConfigSource.default)
    WorkerConfigLoader.load(source).value.sweepEvery shouldBe None
  }

  it should "answer a ConfigurationError naming an invalid or mistyped key" in {
    val invalid = ConfigSource.string("llm4s.agent.worker.concurrency = 0").withFallback(ConfigSource.default)
    WorkerConfigLoader.load(invalid).left.value shouldBe a[ConfigurationError]
    val mistyped = ConfigSource.string("llm4s.agent.worker.pollInterval = soon").withFallback(ConfigSource.default)
    val error    = WorkerConfigLoader.load(mistyped).left.value
    error shouldBe a[ConfigurationError]
    error.message should include("pollInterval")
  }
}
