package org.llm4s.micronaut

import io.micronaut.context.ApplicationContext
import io.micronaut.health.HealthStatus
import io.micronaut.management.health.indicator.{ HealthIndicator, HealthResult }
import org.reactivestreams.{ Publisher, Subscriber, Subscription }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.{ CompletableFuture, TimeUnit }
import scala.jdk.CollectionConverters.*

class HealthIndicatorSpec extends AnyFlatSpec with Matchers with MicronautSupport {

  /** The one result `publisher` gives, as the health endpoint asks for it. */
  private def first(publisher: Publisher[HealthResult]): HealthResult = {
    val result = new CompletableFuture[HealthResult]()
    publisher.subscribe(new Subscriber[HealthResult] {
      override def onSubscribe(s: Subscription): Unit = s.request(1)
      override def onNext(t: HealthResult): Unit      = { result.complete(t); () }
      override def onError(t: Throwable): Unit        = { result.completeExceptionally(t); () }
      override def onComplete(): Unit = { result.completeExceptionally(new NoSuchElementException("no result")); () }
    })
    result.get(20, TimeUnit.SECONDS)
  }

  private def indicator(context: ApplicationContext): HealthIndicator =
    context
      .getBeansOfType(classOf[HealthIndicator])
      .asScala
      .find(_.getClass.getName.startsWith("org.llm4s."))
      .getOrElse(fail("llm4s has no health indicator"))

  private def check(context: ApplicationContext): (HealthStatus, Map[String, Any]) = {
    val result = first(indicator(context).getResult)
    result.getName shouldBe "llm4s"
    result.getStatus -> result.getDetails.asInstanceOf[java.util.Map[String, Any]].asScala.toMap
  }

  "The health indicator" should "report the configured client without calling the provider" in withStub() { stub =>
    withContext(section("main", "small", stub)) { context =>
      check(context) shouldBe (HealthStatus.UP -> Map(
        "section"  -> "main",
        "provider" -> "ollama",
        "model"    -> "small",
        "probe"    -> "disabled"
      ))
      stub.models shouldBe empty
    }
  }

  it should "be DOWN, saying why, when the client cannot be built" in
    withContext(Map("llm4s.providers.main.provider" -> "nobody", "llm4s.providers.main.model" -> "m")) { context =>
      val (status, details) = check(context)
      status shouldBe HealthStatus.DOWN
      details("error").toString should include("nobody")
    }

  it should "be DOWN, naming the placeholder, when llm4s.default-provider has one with no value" in withStub() { stub =>
    withContext(section("main", "small", stub) + ("llm4s.default-provider" -> "${NO_SUCH_SECTION}")) { context =>
      val (status, details) = check(context)
      status shouldBe HealthStatus.DOWN
      details("error").toString should include("NO_SUCH_SECTION")
    }
  }

  it should "send one token when the probe is on, and reuse the answer" in withStub() { stub =>
    withContext(section("main", "small", stub) + ("llm4s.health.probe" -> "true")) { context =>
      val (status, details) = check(context)
      status shouldBe HealthStatus.UP
      details("probe") shouldBe "ok"
      check(context)._1 shouldBe HealthStatus.UP
      stub.models shouldBe List("small")
      stub.bodies.head("options")("num_predict").num shouldBe 1
    }
  }

  it should "probe again once the answer is older than probe-ttl" in withStub() { stub =>
    val properties = section("main", "small", stub) +
      ("llm4s.health.probe" -> "true") + ("llm4s.health.probe-ttl" -> "1ms")
    withContext(properties) { context =>
      check(context)
      Thread.sleep(20)
      check(context)
      stub.models should have size 2
    }
  }

  it should "be DOWN when the provider fails, without the key its message held" in
    withStub(new StubModel(status = 401)) { stub =>
      withContext(section("main", "small", stub) + ("llm4s.health.probe" -> "true")) { context =>
        val (status, details) = check(context)
        status shouldBe HealthStatus.DOWN
        details("probe") shouldBe "failed"
        (details("error").toString should not).include("sk-abcdef123456789")
      }
    }

  it should "be DOWN when the provider does not answer within probe-timeout" in
    withStub(new StubModel(delayMillis = 3000)) { stub =>
      val properties = section("main", "small", stub) +
        ("llm4s.health.probe" -> "true") + ("llm4s.health.probe-timeout" -> "100ms")
      withContext(properties) { context =>
        val (status, details) = check(context)
        status shouldBe HealthStatus.DOWN
        details("probe") shouldBe "timeout"
        details("error").toString should include("100 ms")
      }
    }

  it should "not be there with llm4s.health.enabled=false, nor with llm4s.enabled=false" in withStub() { stub =>
    List("llm4s.health.enabled", "llm4s.enabled").foreach { switch =>
      withContext(section("main", "small", stub) + (switch -> "false")) { context =>
        context
          .getBeansOfType(classOf[HealthIndicator])
          .asScala
          .map(_.getClass.getName)
          .filter(_.startsWith("org.llm4s.")) shouldBe empty
      }
    }
  }
}
