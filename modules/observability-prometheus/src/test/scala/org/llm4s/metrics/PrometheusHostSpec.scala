package org.llm4s.metrics

import io.prometheus.metrics.model.registry.PrometheusRegistry
import org.llm4s.config.MetricsConfigLoader
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import pureconfig.ConfigSource

import java.net.URI
import java.net.http.{ HttpClient, HttpRequest, HttpResponse }

class PrometheusHostSpec extends AnyFlatSpec with Matchers {

  "PrometheusEndpoint" should "serve metrics on the chosen host" in {
    val endpoint = PrometheusEndpoint.start("127.0.0.1", 0, new PrometheusRegistry()).toOption.get
    try {
      endpoint.url shouldBe s"http://127.0.0.1:${endpoint.port}/metrics"
      val request  = HttpRequest.newBuilder(URI.create(endpoint.url)).GET().build()
      val response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString())
      response.statusCode() shouldBe 200
    } finally endpoint.stop()
  }

  it should "return an error naming an unresolvable host" in {
    val result = PrometheusEndpoint.start("host.invalid", 0, new PrometheusRegistry())
    result.foreach(_.stop())
    result.left.map(_.message).left.getOrElse("") should include("host.invalid")
  }

  "MetricsConfigLoader" should "start the endpoint on the configured host" in {
    val source = ConfigSource.string(
      """llm4s.metrics { enabled = true, prometheus { host = "127.0.0.1", port = 0 } }"""
    )
    val endpoint = MetricsConfigLoader.load(source).toOption.flatMap(_._2).get
    try endpoint.host shouldBe Some("127.0.0.1")
    finally endpoint.stop()
  }
}
