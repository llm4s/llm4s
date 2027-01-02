package org.llm4s.micronaut

import org.llm4s.agent.graph.InMemoryCheckpointer
import org.llm4s.javaapi.{ AgentStatusKind, JAgent, JTool }
import org.llm4s.trace.{ TraceEvent, Tracing }
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.CopyOnWriteArrayList
import scala.jdk.CollectionConverters.*

class AgentBeanSpec extends AnyFlatSpec with Matchers with MicronautSupport {

  private val on = "llm4s.agent.enabled" -> "true"

  private def weather: JTool =
    JTool
      .builder("weather", "The current weather in a city")
      .param("city", classOf[String], "City name")
      .handler(_ => "sunny")
      .build()
      .get()

  "The agent" should "not be there unless it is switched on" in withStub() { stub =>
    withContext(section("main", "small", stub))(_.containsBean(classOf[JAgent]) shouldBe false)
  }

  it should "run on the default client with the configured prompt and the JTool beans" in withStub() { stub =>
    val properties = section("main", "small", stub) + on + ("llm4s.agent.system-prompt" -> "Be brief.")
    withContext(properties, singletons = Seq(weather)) { context =>
      val result = context.getBean(classOf[JAgent]).run("How is the weather?").get()
      result.status().answer().get() shouldBe "Hello from the stub"
      val body = stub.bodies.head
      body("model").str shouldBe "small"
      body("messages")(0)("content").str shouldBe "Be brief."
      body("tools")(0)("function")("name").str shouldBe "weather"
    }
  }

  it should "keep its threads in the application's Checkpointer" in withStub() { stub =>
    val checkpointer = new InMemoryCheckpointer()
    val properties   = section("main", "small", stub) + on
    withContext(properties, singletons = Seq(checkpointer)) { context =>
      context.getBean(classOf[JAgent]).run("thread-1", "First question").isSuccess shouldBe true
    }
    withContext(properties, singletons = Seq(checkpointer)) { context =>
      context.getBean(classOf[JAgent]).run("thread-1", "Second question").isSuccess shouldBe true
    }
    stub.bodies.last.render() should include("First question")
  }

  it should "ask for a whole reply, and for a streamed one with llm4s.agent.streaming=true" in withStub() { stub =>
    List(Map.empty[String, String], Map("llm4s.agent.streaming" -> "true")).foreach { streaming =>
      withContext(section("main", "small", stub) + on ++ streaming) { context =>
        context.getBean(classOf[JAgent]).run("Hi").get().answer().get() shouldBe "Hello from the stub"
      }
    }
    stub.bodies.map(_("stream").bool) shouldBe List(false, true)
  }

  it should "stop at llm4s.agent.max-steps and at llm4s.agent.max-tokens" in {
    val callsTheTool =
      """{"role":"assistant","content":"","tool_calls":[{"function":{"name":"weather","arguments":{"city":"Pune"}}}]}"""
    List(
      "max-steps"  -> AgentStatusKind.STEP_LIMIT_REACHED,
      "max-tokens" -> AgentStatusKind.TOKEN_LIMIT_REACHED
    ).foreach { (setting, status) =>
      withStub(new StubModel(message = callsTheTool)) { stub =>
        val properties = section("main", "small", stub) + on + (s"llm4s.agent.$setting" -> "1")
        withContext(properties, singletons = Seq(weather)) { context =>
          context.getBean(classOf[JAgent]).run("Weather?").get().status().kind() shouldBe status
          stub.bodies should have size 1
        }
      }
    }
  }

  it should "fail a turn that takes longer than llm4s.agent.timeout" in
    withStub(new StubModel(delayMillis = 2000)) { stub =>
      withContext(section("main", "small", stub) + on + ("llm4s.agent.timeout" -> "100ms")) { context =>
        val result = context.getBean(classOf[JAgent]).run("Hi")
        result.isFailure shouldBe true
        result.getError().getMessage should include("exceeded its deadline")
      }
    }

  it should "report to the application's Tracing under llm4s.agent.id" in withStub() { stub =>
    val events = new CopyOnWriteArrayList[TraceEvent]()
    val tracing = new Tracing {
      override def traceEvent(event: TraceEvent): Result[Unit] = { events.add(event); Right(()) }
    }
    val properties = section("main", "small", stub) + on + ("llm4s.agent.id" -> "weather-bot")
    withContext(properties, singletons = Seq(tracing)) { context =>
      context.getBean(classOf[JAgent]).run("Hi").isSuccess shouldBe true
    }
    events.asScala.collect { case ended: TraceEvent.AgentRunEnded => ended.agent } shouldBe List("weather-bot")
  }

  it should "say which setting is wrong" in withStub() { stub =>
    List("timeout" -> "0s", "max-tokens" -> "0", "max-steps" -> "0").foreach { (setting, value) =>
      withContext(section("main", "small", stub) + on + (s"llm4s.agent.$setting" -> value)) { context =>
        messages(intercept[Exception](context.getBean(classOf[JAgent]))) should include(s"llm4s.agent.$setting")
      }
    }
  }
}
