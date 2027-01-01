package org.llm4s.micronaut

import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.llm4s.javaapi.JEmbeddingClient
import org.llm4s.metrics.{ MetricsCollector, MockMetricsCollector }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class EmbeddingAndMetricsSpec extends AnyFlatSpec with Matchers with MicronautSupport {

  "The embedding client" should "be the one llm4s.embeddings.model names" in withStub() { stub =>
    val properties =
      Map("llm4s.embeddings.model" -> "ollama/stub-embed", "llm4s.embeddings.ollama.base-url" -> stub.url)
    withContext(properties) { context =>
      val vectors = context.getBean(classOf[JEmbeddingClient]).embed(java.util.List.of("text")).get()
      vectors.dimensions() shouldBe 3
      stub.models shouldBe List("stub-embed")
    }
  }

  it should "not be there without a model" in withStub() { stub =>
    withContext(section("main", "small", stub))(_.containsBean(classOf[JEmbeddingClient]) shouldBe false)
  }

  it should "name the property when it cannot be built" in
    withContext(Map("llm4s.embeddings.model" -> "no-provider-here")) { context =>
      messages(intercept[Exception](context.getBean(classOf[JEmbeddingClient]))) should include(
        "llm4s.embeddings.model"
      )
    }

  "A MeterRegistry bean" should "receive the client's metrics" in withStub() { stub =>
    val registry = new SimpleMeterRegistry()
    withContext(section("main", "small", stub), singletons = Seq(registry)) { context =>
      (context.getBean(classOf[MeterRegistry]) should be).theSameInstanceAs(registry)
      client(context).complete("Hi").isSuccess shouldBe true
      registry.get("llm4s.requests").tag("status", "success").counter().count() shouldBe 1.0
    }
  }

  "The application's own MetricsCollector" should "be told of the calls too" in withStub() { stub =>
    val registry = new SimpleMeterRegistry()
    val own      = new MockMetricsCollector()
    withContext(section("main", "small", stub), singletons = Seq(registry, own)) { context =>
      client(context).complete("Hi").isSuccess shouldBe true
      own.totalRequests shouldBe 1
      registry.get("llm4s.requests").counter().count() shouldBe 1.0
    }
  }

  "An application without a MeterRegistry" should "have no collector" in withStub() { stub =>
    withContext(section("main", "small", stub))(_.containsBean(classOf[MetricsCollector]) shouldBe false)
  }
}
