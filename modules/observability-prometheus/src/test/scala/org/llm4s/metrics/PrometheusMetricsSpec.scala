package org.llm4s.metrics

import io.prometheus.metrics.model.registry.PrometheusRegistry
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import scala.concurrent.duration._
import scala.jdk.CollectionConverters._

/**
 * Unit tests for PrometheusMetrics.
 *
 * Tests metric recording functionality through the MetricsCollector interface.
 */
class PrometheusMetricsSpec extends AnyWordSpec with Matchers {

  "PrometheusMetrics.create" should {
    "create an instance without HTTP server" in {
      val metrics = PrometheusMetrics.create()
      metrics should not be null
    }

    "have a working registry" in {
      val metrics = PrometheusMetrics.create()
      metrics.registry should not be null
    }
  }

  "PrometheusEndpoint" should {
    "start HTTP server on specified port" in {
      val registry = new PrometheusRegistry()
      val result   = PrometheusEndpoint.start(port = 0, registry) // OS assigns port

      (result should be).a(Symbol("right"))

      result.foreach { endpoint =>
        endpoint.port should be > 0 // Verify OS assigned a port
        endpoint.stop()
      }
    }

    "fail if port is already in use" in {
      val registry   = new PrometheusRegistry()
      val endpoint1  = PrometheusEndpoint.start(port = 0, registry).toOption.get
      val actualPort = endpoint1.port

      try {
        val result2 = PrometheusEndpoint.start(port = actualPort, registry)
        (result2 should be).a(Symbol("left"))
      } finally endpoint1.stop()
    }
  }

  "MetricsCollector.observeRequest" should {
    "increment requests counter with success status" in {
      val metrics = PrometheusMetrics.create()

      metrics.observeRequest("openai", "gpt-4o", Outcome.Success, 1.5.seconds)

      val requestsTotal = getMetricValue(
        metrics.registry,
        "llm4s_requests_total",
        Map(
          "provider" -> "openai",
          "model"    -> "gpt-4o",
          "status"   -> "success"
        )
      )

      requestsTotal shouldBe 1.0
    }

    "record latency in histogram" in {
      val metrics = PrometheusMetrics.create()

      metrics.observeRequest("openai", "gpt-4o", Outcome.Success, 1.5.seconds)

      val histogramCount = getHistogramCount(
        metrics.registry,
        "llm4s_request_duration_seconds",
        Map(
          "provider" -> "openai",
          "model"    -> "gpt-4o"
        )
      )

      histogramCount shouldBe 1.0
    }

    "record multiple requests" in {
      val metrics = PrometheusMetrics.create()

      metrics.observeRequest("openai", "gpt-4o", Outcome.Success, 1.second)
      metrics.observeRequest("openai", "gpt-4o", Outcome.Success, 2.seconds)
      metrics.observeRequest("anthropic", "claude-3-5-sonnet-latest", Outcome.Success, 1.5.seconds)

      val openaiRequests = getMetricValue(
        metrics.registry,
        "llm4s_requests_total",
        Map(
          "provider" -> "openai",
          "model"    -> "gpt-4o",
          "status"   -> "success"
        )
      )

      val anthropicRequests = getMetricValue(
        metrics.registry,
        "llm4s_requests_total",
        Map(
          "provider" -> "anthropic",
          "model"    -> "claude-3-5-sonnet-latest",
          "status"   -> "success"
        )
      )

      openaiRequests shouldBe 2.0
      anthropicRequests shouldBe 1.0
    }

    "record errors with error kind" in {
      val metrics = PrometheusMetrics.create()

      metrics.observeRequest("openai", "gpt-4o", Outcome.Error(ErrorKind.RateLimit), 500.millis)

      val requests = getMetricValue(
        metrics.registry,
        "llm4s_requests_total",
        Map(
          "provider" -> "openai",
          "model"    -> "gpt-4o",
          "status"   -> "error_rate_limit"
        )
      )

      requests shouldBe 1.0
    }

    "handle multiple error types" in {
      val metrics = PrometheusMetrics.create()

      metrics.observeRequest("openai", "gpt-4o", Outcome.Error(ErrorKind.RateLimit), 500.millis)
      metrics.observeRequest("openai", "gpt-4o", Outcome.Error(ErrorKind.Authentication), 100.millis)
      metrics.observeRequest("openai", "gpt-4o", Outcome.Error(ErrorKind.RateLimit), 600.millis)

      val rateLimitErrors = getMetricValue(
        metrics.registry,
        "llm4s_requests_total",
        Map(
          "provider" -> "openai",
          "model"    -> "gpt-4o",
          "status"   -> "error_rate_limit"
        )
      )

      val authErrors = getMetricValue(
        metrics.registry,
        "llm4s_requests_total",
        Map(
          "provider" -> "openai",
          "model"    -> "gpt-4o",
          "status"   -> "error_authentication"
        )
      )

      rateLimitErrors shouldBe 2.0
      authErrors shouldBe 1.0
    }
  }

  "MetricsCollector.addTokens" should {
    "record the output tokens when the input count is negative, and the reverse (#3599)" in {
      val metrics = PrometheusMetrics.create()

      metrics.addTokens("openai", "gpt-4o", -5L, 7L)
      metrics.addTokens("anthropic", "claude", 11L, -3L)

      def tokens(provider: String, model: String, tokenType: String) =
        getMetricValue(
          metrics.registry,
          "llm4s_tokens_total",
          Map("provider" -> provider, "model" -> model, "type" -> tokenType)
        )

      tokens("openai", "gpt-4o", "output") shouldBe 7.0
      tokens("anthropic", "claude", "input") shouldBe 11.0
    }

    "record input and output tokens separately" in {
      val metrics = PrometheusMetrics.create()

      metrics.addTokens("openai", "gpt-4o", 100L, 50L)

      val inputTokens = getMetricValue(
        metrics.registry,
        "llm4s_tokens_total",
        Map(
          "provider" -> "openai",
          "model"    -> "gpt-4o",
          "type"     -> "input"
        )
      )

      val outputTokens = getMetricValue(
        metrics.registry,
        "llm4s_tokens_total",
        Map(
          "provider" -> "openai",
          "model"    -> "gpt-4o",
          "type"     -> "output"
        )
      )

      inputTokens shouldBe 100.0
      outputTokens shouldBe 50.0
    }

    "accumulate tokens across multiple calls" in {
      val metrics = PrometheusMetrics.create()

      metrics.addTokens("openai", "gpt-4o", 100L, 50L)
      metrics.addTokens("openai", "gpt-4o", 200L, 75L)

      val inputTokens = getMetricValue(
        metrics.registry,
        "llm4s_tokens_total",
        Map(
          "provider" -> "openai",
          "model"    -> "gpt-4o",
          "type"     -> "input"
        )
      )

      val outputTokens = getMetricValue(
        metrics.registry,
        "llm4s_tokens_total",
        Map(
          "provider" -> "openai",
          "model"    -> "gpt-4o",
          "type"     -> "output"
        )
      )

      inputTokens shouldBe 300.0  // 100 + 200
      outputTokens shouldBe 125.0 // 50 + 75
    }
  }

  "PrometheusMetrics histogram buckets" should {
    "correctly distribute latencies" in {
      val metrics = PrometheusMetrics.create()

      // Record various latencies
      metrics.observeRequest("openai", "gpt-4o", Outcome.Success, 50.millis)   // 0.05s - should be in le=0.1
      metrics.observeRequest("openai", "gpt-4o", Outcome.Success, 500.millis)  // 0.5s - should be in le=0.5
      metrics.observeRequest("openai", "gpt-4o", Outcome.Success, 1.5.seconds) // 1.5s - should be in le=2.0
      metrics.observeRequest("openai", "gpt-4o", Outcome.Success, 6.seconds)   // 6s - should be in le=10.0

      val le01 = getHistogramBucketValue(
        metrics.registry,
        "llm4s_request_duration_seconds",
        Map(
          "provider" -> "openai",
          "model"    -> "gpt-4o"
        ),
        "0.1"
      )

      val le05 = getHistogramBucketValue(
        metrics.registry,
        "llm4s_request_duration_seconds",
        Map(
          "provider" -> "openai",
          "model"    -> "gpt-4o"
        ),
        "0.5"
      )

      val le20 = getHistogramBucketValue(
        metrics.registry,
        "llm4s_request_duration_seconds",
        Map(
          "provider" -> "openai",
          "model"    -> "gpt-4o"
        ),
        "2.0"
      )

      le01 shouldBe 1.0 // Only first request
      le05 shouldBe 2.0 // First two requests
      le20 shouldBe 3.0 // First three requests
    }
  }

  "MetricsCollector.recordCost" should {
    "record cost in USD" in {
      val metrics = PrometheusMetrics.create()

      metrics.recordCost("openai", "gpt-4o", 0.05)

      val cost = getMetricValue(
        metrics.registry,
        "llm4s_cost_usd_total",
        Map(
          "provider" -> "openai",
          "model"    -> "gpt-4o"
        )
      )

      cost shouldBe 0.05 +- 0.001
    }

    "accumulate costs" in {
      val metrics = PrometheusMetrics.create()

      metrics.recordCost("openai", "gpt-4o", 0.05)
      metrics.recordCost("openai", "gpt-4o", 0.03)

      val cost = getMetricValue(
        metrics.registry,
        "llm4s_cost_usd_total",
        Map(
          "provider" -> "openai",
          "model"    -> "gpt-4o"
        )
      )

      cost shouldBe 0.08 +- 0.001
    }

    // The Prometheus client refuses only a negative increment; NaN or infinity would stick in the counter (#3599)
    "drop a negative, NaN or infinite cost" in {
      val metrics = PrometheusMetrics.create()

      metrics.recordCost("openai", "gpt-4o", 1.0)
      Seq(-1.0, Double.NaN, Double.PositiveInfinity, Double.NegativeInfinity).foreach { bad =>
        noException should be thrownBy metrics.recordCost("openai", "gpt-4o", bad)
      }

      getMetricValue(
        metrics.registry,
        "llm4s_cost_usd_total",
        Map("provider" -> "openai", "model" -> "gpt-4o")
      ) shouldBe 1.0
    }
  }

  "MetricsCollector.noop" should {
    "not throw on any operation" in {
      val metrics = MetricsCollector.noop

      noException should be thrownBy {
        metrics.observeRequest("openai", "gpt-4o", Outcome.Success, 1.second)
        metrics.addTokens("openai", "gpt-4o", 100L, 50L)
        metrics.recordCost("openai", "gpt-4o", 0.05)
        metrics.observeRequest("openai", "gpt-4o", Outcome.Error(ErrorKind.RateLimit), 500.millis)
      }
    }
  }

  // Helper methods for extracting metric values

  "PrometheusMetrics label caps" should {
    def cost(metrics: PrometheusMetrics, provider: String, model: String): Double =
      getMetricValue(metrics.registry, "llm4s_cost_usd_total", Map("provider" -> provider, "model" -> model))

    "record the first 64 providers as given and any further provider as other" in {
      val metrics = PrometheusMetrics.create()

      (1 to 64).foreach(i => metrics.recordCost(s"provider-$i", "gpt", 1.0))
      metrics.recordCost("provider-65", "gpt", 1.0)
      metrics.recordCost("provider-66", "gpt", 2.0)

      cost(metrics, "provider-1", "gpt") shouldBe 1.0
      cost(metrics, "provider-64", "gpt") shouldBe 1.0
      cost(metrics, "provider-65", "gpt") shouldBe 0.0
      cost(metrics, "other", "gpt") shouldBe 3.0
    }

    "record the first 256 models as given and any further model as other" in {
      val metrics = PrometheusMetrics.create()

      (1 to 256).foreach(i => metrics.recordCost("openai", s"model-$i", 1.0))
      metrics.recordCost("openai", "model-257", 4.0)

      cost(metrics, "openai", "model-256") shouldBe 1.0
      cost(metrics, "openai", "model-257") shouldBe 0.0
      cost(metrics, "openai", "other") shouldBe 4.0
    }

    "keep a value admitted before the cap recording under its own series after it" in {
      val metrics = PrometheusMetrics.create()

      (1 to 64).foreach(i => metrics.recordCost(s"provider-$i", "gpt", 1.0))
      metrics.recordCost("provider-65", "gpt", 1.0)
      metrics.recordCost("provider-1", "gpt", 5.0)

      cost(metrics, "provider-1", "gpt") shouldBe 6.0
      cost(metrics, "other", "gpt") shouldBe 1.0
    }

    "cap the provider on every recording method, as one set" in {
      val metrics = PrometheusMetrics.create()
      (1 to 64).foreach(i => metrics.recordCost(s"provider-$i", "gpt", 1.0))

      metrics.observeRequest("provider-65", "gpt", Outcome.Error(ErrorKind.RateLimit), 1.second)
      metrics.addTokens("provider-66", "gpt", 3L, 4L)

      getMetricValue(
        metrics.registry,
        "llm4s_requests_total",
        Map("provider" -> "other", "model" -> "gpt", "status" -> "error_rate_limit")
      ) shouldBe 1.0
      getMetricValue(metrics.registry, "llm4s_errors_total", Map("provider" -> "other")) shouldBe 1.0
      getMetricValue(
        metrics.registry,
        "llm4s_tokens_total",
        Map("provider" -> "other", "model" -> "gpt", "type" -> "input")
      ) shouldBe 3.0
      getMetricValue(
        metrics.registry,
        "llm4s_tokens_total",
        Map("provider" -> "other", "model" -> "gpt", "type" -> "output")
      ) shouldBe 4.0
    }

    "never create more series than the caps allow, however many names a caller passes" in {
      val metrics = PrometheusMetrics.create()

      (1 to 1000).foreach(i => metrics.recordCost(s"provider-$i", "gpt", 1.0))
      (1 to 1000).foreach(i => metrics.recordCost("openai", s"model-$i", 1.0))

      // First loop: providers 1-64 and `other`, each with model "gpt": 65 series. Second loop: the provider set is
      // full, so "openai" is `other`; the model set holds "gpt", so models 1-255 are admitted and the rest are
      // `other`: 255 + 1 more. 321 series for 2000 names (an uncapped collector has 2000).
      seriesCount(metrics.registry, "llm4s_cost_usd_total") shouldBe 321
    }

    "record a null or blank provider or model as unknown" in {
      val metrics = PrometheusMetrics.create()

      metrics.recordCost(null, "  ", 2.0)
      metrics.recordCost("", null, 3.0)

      cost(metrics, "unknown", "unknown") shouldBe 5.0
    }

    "keep the caps per collector, with no state shared between two" in {
      val first  = PrometheusMetrics.create()
      val second = PrometheusMetrics.create()

      (1 to 65).foreach(i => first.recordCost(s"provider-$i", "gpt", 1.0))
      second.recordCost("provider-65", "gpt", 1.0)

      cost(first, "other", "gpt") shouldBe 1.0
      cost(second, "provider-65", "gpt") shouldBe 1.0
    }
  }

  private def seriesCount(registry: PrometheusRegistry, name: String): Int =
    registry
      .scrape()
      .stream()
      .iterator()
      .asScala
      .find(_.getMetadata.getName == name.stripSuffix("_total"))
      .map(_.getDataPoints.size())
      .getOrElse(0)

  private def getMetricValue(registry: PrometheusRegistry, name: String, labels: Map[String, String]): Double = {
    // Prometheus 1.x automatically strips _total suffix from counter names
    val lookupName = name.stripSuffix("_total")
    val snapshots  = registry.scrape()

    snapshots
      .stream()
      .iterator()
      .asScala
      .find(_.getMetadata.getName == lookupName)
      .flatMap { metricSnapshot =>
        metricSnapshot.getDataPoints
          .iterator()
          .asScala
          .find { dataPoint =>
            val dpLabels = dataPoint.getLabels.iterator().asScala.map(l => l.getName -> l.getValue).toMap
            labels.forall { case (k, v) => dpLabels.get(k).contains(v) }
          }
          .map { dataPoint =>
            dataPoint match {
              case c: io.prometheus.metrics.model.snapshots.CounterSnapshot.CounterDataPointSnapshot =>
                c.getValue
              case h: io.prometheus.metrics.model.snapshots.HistogramSnapshot.HistogramDataPointSnapshot =>
                h.getCount.toDouble
              case _ => 0.0
            }
          }
      }
      .getOrElse(0.0)
  }

  private def getHistogramCount(registry: PrometheusRegistry, name: String, labels: Map[String, String]): Double = {
    // Prometheus 1.x automatically strips _total suffix from counter names (not applicable to histograms, but for consistency)
    val lookupName = name.stripSuffix("_total")
    val snapshots  = registry.scrape()

    snapshots
      .stream()
      .iterator()
      .asScala
      .find(_.getMetadata.getName == lookupName)
      .flatMap { metricSnapshot =>
        metricSnapshot.getDataPoints
          .iterator()
          .asScala
          .find { dataPoint =>
            val dpLabels = dataPoint.getLabels.iterator().asScala.map(l => l.getName -> l.getValue).toMap
            labels.forall { case (k, v) => dpLabels.get(k).contains(v) }
          }
          .collect { case h: io.prometheus.metrics.model.snapshots.HistogramSnapshot.HistogramDataPointSnapshot =>
            h.getCount.toDouble
          }
      }
      .getOrElse(0.0)
  }

  private def getHistogramBucketValue(
    registry: PrometheusRegistry,
    name: String,
    labels: Map[String, String],
    le: String
  ): Double = {
    // Prometheus 1.x automatically strips _total suffix from counter names (not applicable to histograms, but for consistency)
    val lookupName = name.stripSuffix("_total")
    val snapshots  = registry.scrape()

    snapshots
      .stream()
      .iterator()
      .asScala
      .find(_.getMetadata.getName == lookupName)
      .flatMap { metricSnapshot =>
        metricSnapshot.getDataPoints
          .iterator()
          .asScala
          .find { dataPoint =>
            val dpLabels = dataPoint.getLabels.iterator().asScala.map(l => l.getName -> l.getValue).toMap
            labels.forall { case (k, v) => dpLabels.get(k).contains(v) }
          }
          .collect { case h: io.prometheus.metrics.model.snapshots.HistogramSnapshot.HistogramDataPointSnapshot =>
            val leValue = le.toDouble
            // Sum all buckets up to and including the requested upper bound (cumulative count)
            h.getClassicBuckets
              .iterator()
              .asScala
              .filter(_.getUpperBound <= leValue + 0.0001) // Include bucket if upperBound <= requested le
              .map(_.getCount.toDouble)
              .sum
          }
      }
      .getOrElse(0.0)
  }
}
