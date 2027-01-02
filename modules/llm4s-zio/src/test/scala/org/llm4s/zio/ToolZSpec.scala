package org.llm4s.zio

import org.llm4s.agent.{ Agent, AgentStatus }
import org.llm4s.error.{ SimpleError, ValidationError }
import org.llm4s.schema.SchemaOf
import org.llm4s.testkit.{ AfterToolResult, EndsWithUser, Reply, ScriptedLLMClient }
import org.llm4s.toolapi.{ ToolCallError, ToolCallRequest, ToolRegistry }
import upickle.default.ReadWriter
import zio.{ FiberRef, Runtime, ZIO, ZLayer, durationInt }
import zio.test.*

import java.util.concurrent.{ CountDownLatch, TimeUnit }
import java.util.concurrent.atomic.AtomicBoolean

object ToolZSpec extends ZIOSpecDefault {

  final case class WeatherArgs(city: String) derives SchemaOf, ReadWriter
  final case class Forecast(city: String, celsius: Double, traceTag: String = "") derives ReadWriter

  enum NonObjectArg derives SchemaOf, ReadWriter {
    case One, Two
  }

  final case class WeatherService(celsiusByCity: Map[String, Double])

  final case class DomainError(code: Int, detail: String)
  given ToolErrorRenderer[DomainError] with {
    def render(error: DomainError): String = s"E${error.code}: ${error.detail}"
  }

  val spec = suite("ToolZ")(
    test("runs a ZIO[R, E, B] tool inside AgentZ preserving services in R and FiberRef context") {
      val client = ScriptedLLMClient.respondingTo {
        case AfterToolResult("get_weather", body) if body.contains("18.5") && body.contains("req-99") =>
          Reply.text("Oslo is 18.5 degrees (trace req-99).")
        case EndsWithUser(_) =>
          Reply.toolCall("get_weather", """{"city": "Oslo"}""")
      }

      val program = for {
        traceRef <- FiberRef.make("none")
        result <- traceRef.locally("req-99") {
          for {
            tool <- ToolZ.of[WeatherService, String, WeatherArgs, Forecast](
              "get_weather",
              "Gets weather for a city"
            ) { args =>
              for {
                svc   <- ZIO.service[WeatherService]
                trace <- traceRef.get
                temp  <- ZIO.fromOption(svc.celsiusByCity.get(args.city)).orElseFail(s"missing city: ${args.city}")
              } yield Forecast(args.city, temp, trace)
            }
            registry <- ZIO.fromEither(ToolRegistry.of(Seq(tool)))
            agent    <- ZIO.fromEither(Agent.builder("zio-weather", client).withTools(registry).build())
            run      <- AgentZ(agent).run("Weather in Oslo?")
          } yield run
        }
      } yield assertTrue(result.status == AgentStatus.Completed("Oslo is 18.5 degrees (trace req-99)."))

      ZIO.scoped(program).provideLayer(ZLayer.succeed(WeatherService(Map("Oslo" -> 18.5))))
    },
    test("maps typed errors, LLMError, Throwable, and defects to tool errors the model sees") {
      val client = ScriptedLLMClient.respondingTo {
        case AfterToolResult("typed_fail", body) if body.contains("E404: city missing") =>
          Reply.text("Handled domain error E404.")
        case EndsWithUser(_) =>
          Reply.toolCall("typed_fail", """{"city": "Atlantis"}""")
      }

      for {
        domainTool <- ToolZ.of[Any, DomainError, WeatherArgs, Forecast]("typed_fail", "Typed error")(_ =>
          ZIO.fail(DomainError(404, "city missing"))
        )
        llmErrTool <- ToolZ.of[Any, org.llm4s.error.LLMError, WeatherArgs, Forecast]("llm_err", "LLMError")(_ =>
          ZIO.fail(SimpleError("quota exceeded"))
        )
        throwableTool <- ToolZ.of[Any, Throwable, WeatherArgs, Forecast]("throw_err", "Throwable")(_ =>
          ZIO.fail(new RuntimeException("connection reset"))
        )
        defectTool <- ToolZ.of[Any, Nothing, WeatherArgs, Forecast]("defect_err", "Defect")(_ =>
          ZIO.die(new IllegalStateException("boom"))
        )
        registry <- ZIO.fromEither(ToolRegistry.of(Seq(domainTool, llmErrTool, throwableTool, defectTool)))
        agent    <- ZIO.fromEither(Agent.builder("zio-errors", client).withTools(registry).build())
        run      <- AgentZ(agent).run("Query")
      } yield {
        val llmRes    = registry.execute(ToolCallRequest("llm_err", ujson.Obj("city" -> "Oslo")))
        val throwRes  = registry.execute(ToolCallRequest("throw_err", ujson.Obj("city" -> "Oslo")))
        val defectRes = registry.execute(ToolCallRequest("defect_err", ujson.Obj("city" -> "Oslo")))
        assertTrue(run.status == AgentStatus.Completed("Handled domain error E404.")) &&
        assertTrue(llmRes.left.exists(_.formatted.contains("quota exceeded"))) &&
        assertTrue(throwRes.left.exists(_.formatted.contains("connection reset"))) &&
        assertTrue(defectRes.left.exists(_.formatted.contains("boom")))
      }
    },
    test("interrupts the in-flight ZIO handler and runs finalizers when AgentZ run is interrupted") {
      val started = new CountDownLatch(1)
      val cleaned = new AtomicBoolean(false)
      val client  = ScriptedLLMClient.sequence(Reply.toolCall("slow_zio", """{"city": "Oslo"}"""))

      for {
        tool <- ToolZ.of[Any, Nothing, WeatherArgs, Forecast]("slow_zio", "Slow tool") { _ =>
          (ZIO.succeed(started.countDown()) *> ZIO.never).ensuring(ZIO.succeed(cleaned.set(true)))
        }
        registry <- ZIO.fromEither(ToolRegistry.of(Seq(tool)))
        agent    <- ZIO.fromEither(Agent.builder("slow-zio-agent", client).withTools(registry).build())
        fiber    <- AgentZ(agent).run("Run slow").fork
        ok       <- ZIO.attemptBlocking(started.await(10, TimeUnit.SECONDS)).orDie
        exit     <- Live.live(fiber.interrupt.timeout(5.seconds))
      } yield assertTrue(ok) && assertTrue(exit.isDefined) && assertTrue(cleaned.get())
    },
    test("propagates ZIO.interrupt, pre-interrupted threads, and schema validation errors") {
      val badSchema =
        ToolZ.fromRuntime[Any, Nothing, NonObjectArg, Forecast]("bad", "bad", Runtime.default)(_ =>
          ZIO.succeed(Forecast("Oslo", 1.0))
        )

      val selfInterruptTool = ToolZ
        .fromRuntime[Any, Nothing, WeatherArgs, Forecast]("self_int", "Interrupts itself", Runtime.default)(_ =>
          ZIO.interrupt
        )
        .toOption
        .get

      val registry = ToolRegistry.of(Seq(selfInterruptTool)).toOption.get
      val res1     = registry.execute(ToolCallRequest("self_int", ujson.Obj("city" -> "Oslo")))
      val wasInt1  = Thread.interrupted()

      Thread.currentThread().interrupt()
      val res2    = registry.execute(ToolCallRequest("self_int", ujson.Obj("city" -> "Oslo")))
      val wasInt2 = Thread.interrupted()

      assertTrue(badSchema.left.exists(_.isInstanceOf[ValidationError])) &&
      assertTrue(res1.left.exists(_.isInstanceOf[ToolCallError.Cancelled])) &&
      assertTrue(wasInt1) &&
      assertTrue(res2.left.exists(_.isInstanceOf[ToolCallError.Cancelled])) &&
      assertTrue(wasInt2)
    }
  )
}
