package org.llm4s.effect.cats

import cats.effect.IO
import cats.effect.kernel.Outcome
import cats.effect.std.Dispatcher
import cats.effect.unsafe.implicits.global
import org.llm4s.agent.{ Agent, AgentStatus }
import org.llm4s.error.{ SimpleError, ValidationError }
import org.llm4s.schema.SchemaOf
import org.llm4s.testkit.{ AfterToolResult, EndsWithUser, Reply, ScriptedLLMClient }
import org.llm4s.toolapi.{ ToolCallError, ToolCallRequest, ToolRegistry }
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import upickle.default.ReadWriter

import java.util.concurrent.{ CountDownLatch, TimeUnit }
import java.util.concurrent.atomic.AtomicBoolean
import scala.concurrent.duration.*

class ToolIOSpec extends AnyFlatSpec with Matchers with EitherValues {

  final case class WeatherArgs(city: String) derives SchemaOf, ReadWriter
  final case class Forecast(city: String, celsius: Double) derives ReadWriter

  enum NonObjectArg derives SchemaOf, ReadWriter {
    case One, Two
  }

  "ToolIO.resource" should "run an IO tool inside an AgentIO run and return the model answer" in {
    val client = ScriptedLLMClient.respondingTo {
      case AfterToolResult("get_weather", body) if body.contains("21") =>
        Reply.text("It is 21.0 degrees in Oslo.")
      case EndsWithUser(_) =>
        Reply.toolCall("get_weather", """{"city": "Oslo"}""")
    }

    val result = ToolIO
      .resource[IO, WeatherArgs, Forecast]("get_weather", "Gets forecast")(args => IO.pure(Forecast(args.city, 21.0)))
      .use { tool =>
        for {
          registry <- IO.fromEither(ToolRegistry.of(Seq(tool)).left.map(LLMException(_)))
          agent <- IO.fromEither(
            Agent.builder("weather-agent", client).withTools(registry).build().left.map(LLMException(_))
          )
          run <- AgentIO[IO](agent).run("What is the weather in Oslo?")
        } yield run
      }
      .unsafeRunSync()

    result.status shouldBe AgentStatus.Completed("It is 21.0 degrees in Oslo.")
    client.callCount shouldBe 2
  }

  "ToolIO.of" should "map failed IO effects (LLMException, throwables, and empty messages) to tool errors the model sees" in {
    Dispatcher
      .parallel[IO]
      .use { implicit dispatcher =>
        val failingLlmTool = ToolIO
          .of[IO, WeatherArgs, Forecast]("fail_llm", "Fails with LLMException")(_ =>
            IO.raiseError(LLMException(SimpleError("upstream unavailable")))
          )
          .value
        val failingRuntimeTool = ToolIO
          .of[IO, WeatherArgs, Forecast]("fail_rt", "Fails with empty exception")(_ =>
            IO.raiseError(new IllegalStateException())
          )
          .value
        val eitherTool = ToolIO
          .either[IO, WeatherArgs, Forecast]("either_tool", "Returns Either[String, R]") { args =>
            if (args.city == "Oslo") IO.pure(Right(Forecast("Oslo", 21.0)))
            else IO.pure(Left("unknown city"))
          }
          .value

        val client = ScriptedLLMClient.respondingTo {
          case AfterToolResult("fail_llm", body) if body.contains("upstream unavailable") =>
            Reply.text("Reported: upstream unavailable")
          case EndsWithUser(_) =>
            Reply.toolCall("fail_llm", """{"city": "Oslo"}""")
        }

        for {
          registry <- IO.fromEither(
            ToolRegistry.of(Seq(failingLlmTool, failingRuntimeTool, eitherTool)).left.map(LLMException(_))
          )
          agent <- IO.fromEither(
            Agent.builder("err-agent", client).withTools(registry).build().left.map(LLMException(_))
          )
          run <- AgentIO[IO](agent).run("Check Oslo")
          rtErr      = registry.execute(ToolCallRequest("fail_rt", ujson.Obj("city" -> "Oslo")))
          eitherOk   = registry.execute(ToolCallRequest("either_tool", ujson.Obj("city" -> "Oslo")))
          eitherLeft = registry.execute(ToolCallRequest("either_tool", ujson.Obj("city" -> "Mars")))
        } yield {
          run.status shouldBe AgentStatus.Completed("Reported: upstream unavailable")
          rtErr.left.value.formatted should include("IllegalStateException")
          eitherOk.value shouldBe ujson.Obj("city" -> "Oslo", "celsius" -> 21.0)
          eitherLeft.left.value.formatted should include("unknown city")
        }
      }
      .unsafeRunSync()
  }

  it should "cancel the in-flight IO handler and run its finalizers when the AgentIO run is cancelled" in {
    val started = new CountDownLatch(1)
    val cleaned = new AtomicBoolean(false)

    val outcome = ToolIO
      .resource[IO, WeatherArgs, Forecast]("slow_weather", "Slow weather lookup") { _ =>
        (IO(started.countDown()) *> IO.never[Forecast]).guarantee(IO(cleaned.set(true)))
      }
      .use { tool =>
        val client = ScriptedLLMClient.sequence(Reply.toolCall("slow_weather", """{"city": "Oslo"}"""))
        for {
          registry <- IO.fromEither(ToolRegistry.of(Seq(tool)).left.map(LLMException(_)))
          agent <- IO.fromEither(
            Agent.builder("slow-agent", client).withTools(registry).build().left.map(LLMException(_))
          )
          fiber   <- AgentIO[IO](agent).run("Weather?").start
          awaited <- IO.blocking(started.await(10, TimeUnit.SECONDS))
          _       <- IO(awaited shouldBe true)
          _       <- fiber.cancel.timeout(5.seconds)
          done    <- fiber.join
        } yield done
      }
      .unsafeRunSync()

    outcome shouldBe a[Outcome.Canceled[?, ?, ?]]
    cleaned.get() shouldBe true
  }

  it should "propagate self-cancellation and already-interrupted threads cleanly" in {
    Dispatcher
      .parallel[IO]
      .use { implicit dispatcher =>
        val selfCancelTool = ToolIO
          .of[IO, WeatherArgs, Forecast]("self_cancel", "Cancels itself")(_ => IO.canceled.as(Forecast("X", 0.0)))
          .value
        val registry = ToolRegistry.of(Seq(selfCancelTool)).value

        IO.blocking {
          val res = registry.execute(ToolCallRequest("self_cancel", ujson.Obj("city" -> "Oslo")))
          res.left.value shouldBe a[ToolCallError.Cancelled]
          Thread.interrupted() shouldBe true

          Thread.currentThread().interrupt()
          val preInterrupted = registry.execute(ToolCallRequest("self_cancel", ujson.Obj("city" -> "Oslo")))
          preInterrupted.left.value shouldBe a[ToolCallError.Cancelled]
          Thread.interrupted() shouldBe true
        }
      }
      .unsafeRunSync()
  }

  it should "reject non-object schemas and invalid arguments like Tool.of" in {
    Dispatcher
      .parallel[IO]
      .use { implicit dispatcher =>
        IO {
          val badSchema = ToolIO.of[IO, NonObjectArg, Forecast]("bad", "bad")(arg => IO.pure(Forecast(arg.toString, 0)))
          badSchema.left.value shouldBe a[ValidationError]

          val valid = ToolIO
            .of[IO, WeatherArgs, Forecast]("weather", "weather")(a => IO.pure(Forecast(a.city, 1.0)))
            .value
          valid.execute(ujson.Obj("city" -> 42)).left.value shouldBe a[ToolCallError.InvalidArguments]
        }
      }
      .unsafeRunSync()

    val resErr = ToolIO
      .resource[IO, NonObjectArg, Forecast]("bad", "bad")(a => IO.pure(Forecast(a.toString, 0)))
      .use(_ => IO.unit)
      .attempt
      .unsafeRunSync()
    resErr.left.value shouldBe a[LLMException]
  }
}
