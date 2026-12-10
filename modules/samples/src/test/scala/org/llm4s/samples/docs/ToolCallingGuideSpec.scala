package org.llm4s.samples.docs

import org.llm4s.agent.Agent
import org.llm4s.llmconnect.model._
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }
import org.llm4s.toolapi.{ Schema, ToolBuilder, ToolRegistry }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

// An agent runs a scripted tool call end to end. This was the tool-calling example of the getting-started testing
// guide, merged into docs/guide/testing-with-the-testkit.md (#3776), whose own agent example
// TestingWithTestkitGuideSpec runs.
class ToolCallingGuideSpec extends AnyFlatSpec with Matchers {

  "Agent" should "invoke weather tool" in {
    var toolWasCalled                = false
    var capturedCity: Option[String] = None

    // A tool that records the arguments it was called with
    val weatherTool = ToolBuilder[String](
      "get_weather",
      "Get weather for a city",
      Schema
        .`object`[Map[String, Any]]("Weather query parameters")
        .withProperty(Schema.property("city", Schema.string("City name")))
    ).withHandler { extractor =>
      toolWasCalled = true
      extractor.getString("city").map { city =>
        capturedCity = Some(city)
        s"Weather in $city: 20°C"
      }
    }.build()

    val client = ScriptedLLMClient.sequence(
      Reply.toolCall("get_weather", """{"city": "London"}"""),
      Reply.text("It is 20°C in London.")
    )

    val outcome = for {
      tool         <- weatherTool
      toolRegistry <- ToolRegistry.of(Seq(tool))
      agent        <- Agent.builder("test-agent", client).withTools(toolRegistry).build()
      _            <- agent.run("What's the weather in London?")
    } yield ()

    outcome.isRight shouldBe true
    toolWasCalled shouldBe true
    capturedCity shouldBe Some("London")
    client.callCount shouldBe 2
    // the second request carries the tool's result back to the model
    client.calls(1).messages.collect { case t: ToolMessage => t.content } shouldBe Seq("Weather in London: 20°C")
  }
}
