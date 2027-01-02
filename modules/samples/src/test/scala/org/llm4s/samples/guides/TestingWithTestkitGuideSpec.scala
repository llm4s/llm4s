package org.llm4s.samples.guides

// The page shows these imports block by block, so each run of them below is one block of the page: keep them in
// this order.
import org.llm4s.llmconnect.model._
import org.llm4s.testkit.{ Reply, ScriptedLLMClient, UnscriptedCallError }
import org.llm4s.testkit.{ AfterCorrection, AfterToolResult, EndsWithUser, LastUser }
import org.llm4s.agent.Agent
import org.llm4s.agent.graph.GraphError
import org.llm4s.error.{ LLMError, ProcessingError, RateLimitError }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.toolapi._
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.llm4s.types.Result
import upickle.default._
import org.llm4s.reliability.{ ReliabilityConfig, ReliableClient, RetryPolicy }
import scala.concurrent.duration._
import scala.collection.mutable.ArrayBuffer
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, Path, Paths }
import scala.annotation.tailrec

import org.llm4s.testutil.GuideMirror

/**
 * The code of `docs/guide/testing-with-the-testkit.md`, compiled and run.
 *
 * Every `scala` block of the page is a run of lines of THIS file, word for word (indentation aside), or of one of
 * the [[TestingWithTestkitGuideSpec.otherSpecs]] - the cats-effect, ZIO and Pekko examples, which run in those
 * modules' own tests, the cassette example, which runs in `llm4s-testkit`'s own tests (`CassetteGuideSpec`), and the
 * MUnit, munit-cats-effect, weaver and ZIO Test suites beside this spec (the integration example is checked
 * against `modules/it` instead, by the tests after it): the last test reads the page and fails if a block is not found in any of them, so the page
 * cannot show code that no longer compiles. Change the page and these specs together.
 */
@org.llm4s.tags.DocsSpec
class TestingWithTestkitGuideSpec extends AnyFlatSpec with Matchers with EitherValues {
  import TestingWithTestkitGuideSpec.*

  private val conversation = Conversation(Seq(UserMessage("Capital of France?")))
  private val options      = CompletionOptions()

  "The first test of the guide" should "script an answer and check what was sent" in {
    val client = ScriptedLLMClient.sequence(Reply.text("Paris"))
    val result = client.complete(Conversation(Seq(UserMessage("Capital of France?"))), CompletionOptions())

    result.map(_.content) shouldBe Right("Paris")
    client.callCount shouldBe 1

    client.calls.head.lastUserText shouldBe Some("Capital of France?")
  }

  "The agent example of the guide" should "run a tool call and the final answer end to end" in {
    val client = ScriptedLLMClient.sequence(
      Reply.toolCall("get_temperature", """{"city": "Oslo"}"""),
      Reply.text("It is 21 degrees in Oslo: pack light layers.")
    )

    packingAdvice(client, "Oslo") shouldBe Right("It is 21 degrees in Oslo: pack light layers.")

    client.callCount shouldBe 2
    client.calls.head.options.tools.map(_.name) shouldBe Seq("get_temperature")
    client.calls(1).messages.last.content should include("21")
  }

  "The failure examples of the guide" should "return the provider's error to the code under test" in {
    val failing = ScriptedLLMClient.sequence(Reply.failure(RateLimitError(ProviderId("openai"))))

    val outcome = packingAdvice(failing, "Oslo")

    outcome.left.map(providerError) shouldBe Left(RateLimitError(ProviderId("openai")))
  }

  it should "retry through ReliableClient and then succeed" in {
    val limited  = RateLimitError(ProviderId("openai"), retryAfter = 1.millis)
    val flaky    = ScriptedLLMClient.sequence(Reply.failure(limited), Reply.text("recovered"))
    val quick    = ReliabilityConfig.default.withRetryPolicy(RetryPolicy.fixedDelay(maxAttempts = 3, delay = 1.millis))
    val reliable = ReliableClient(flaky, "openai", quick)

    reliable.complete(conversation, options).map(_.content) shouldBe Right("recovered")
    flaky.callCount shouldBe 2
  }

  it should "say which call had no reply when the code makes more calls than were scripted" in {
    val error = ScriptedLLMClient.sequence().complete(conversation, options).left.value

    error shouldBe an[UnscriptedCallError]
    error.message should include("no reply is scripted for call 1")
    error.message should include("Capital of France?")
  }

  "The exhaustion check of the guide" should "name the reply the code never asked for" in {
    val client = ScriptedLLMClient.sequence(Reply.text("Paris"), Reply.text("Rome"))
    client.complete(conversation, options)

    client.remaining shouldBe 1
    client.assertExhausted().left.value should include("""reply 2: text "Rome"""")
  }

  it should "pass once every scripted reply was used" in {
    val client = ScriptedLLMClient.sequence(
      Reply.toolCall("get_temperature", """{"city": "Oslo"}"""),
      Reply.text("It is 21 degrees in Oslo: pack light layers.")
    )

    packingAdvice(client, "Oslo")
    client.assertExhausted() shouldBe Right(())
  }

  "The respondingTo example of the guide" should "choose the answer from the conversation" in {
    val client = ScriptedLLMClient.respondingTo {
      case LastUser(text) if text.contains("Oslo")  => Reply.text("cold")
      case LastUser(text) if text.contains("Cairo") => Reply.text("hot")
    }

    client.complete(Conversation(Seq(UserMessage("Weather in Cairo?"))), options).map(_.content) shouldBe Right("hot")
    client.complete(Conversation(Seq(UserMessage("Weather in Oslo?"))), options).map(_.content) shouldBe Right("cold")
  }

  "The extractor examples of the guide" should "script an agent's tool call and its answer from the conversation" in {
    val client = ScriptedLLMClient.respondingTo {
      case EndsWithUser(s"What should I pack for $city today?") =>
        Reply.toolCall("get_temperature", s"""{"city": "$city"}""")
      case AfterToolResult("get_temperature", result) if result.contains("21") =>
        Reply.text("Pack light layers.")
    }

    packingAdvice(client, "Oslo") shouldBe Right("Pack light layers.")
    client.callCount shouldBe 2
  }

  it should "answer the agent's correction request" in {
    val client = ScriptedLLMClient.respondingTo {
      case AfterCorrection() => Reply.text("""{"city": "Oslo", "celsius": 21}""")
      case EndsWithUser(_)   => Reply.text("""{"city": "Oslo", "celsius": "mild"}""")
    }

    val reading = for {
      agent   <- Agent.builder("weather-reader", client).withOutput(temperatureSchema).build()
      run     <- agent.run("How warm is Oslo?")
      reading <- run.decodeOutput[Temperature]
    } yield reading

    reading shouldBe Right(Temperature("Oslo", 21.0))
    client.callCount shouldBe 2
  }

  "The streaming example of the guide" should "replay the answer as chunks" in {
    val client = ScriptedLLMClient.sequence(Reply.text("Hello, world")).withChunkSize(5)

    val chunks = ArrayBuffer.empty[StreamedChunk]
    client.streamComplete(conversation, options)(chunks += _)

    chunks.flatMap(_.contentDelta).mkString shouldBe "Hello, world"
    chunks.last.finishReason shouldBe Some(FinishReason.Stop)
  }

  "The page" should "show only code that this spec contains" in {
    val root = repositoryRoot.getOrElse(fail("no docs/guide above the working directory"))
    val page = read(root.resolve("docs/guide/testing-with-the-testkit.md"))
    val spec = read(
      root.resolve("modules/samples/src/test/scala/org/llm4s/samples/guides/TestingWithTestkitGuideSpec.scala")
    )

    val specs = (spec +: otherSpecs.map(path => read(root.resolve(path)))).map(text => "\n" + normalised(text) + "\n")

    val blocks = scalaBlocks(page).filterNot(isIntegrationExample)
    blocks should not be empty
    blocks.foreach { block =>
      withClue(s"This block of the page is not in any of the specs, line for line:\n$block\n") {
        specs.exists(_.contains("\n" + normalised(block) + "\n")) shouldBe true
      }
    }
  }

  "The integration example of the page" should "be the suite modules/it runs, region by region" in {
    GuideMirror.missingFromPage(Page, IntegrationSuite) shouldBe empty
  }

  it should "differ from that suite only where the suite gates on its tier" in {
    // Every line of the page's block is in a marked region of the suite, except the `assume` gates, which the
    // suite replaces with Tier.require: so the page cannot show code the suite does not compile and run.
    val covered = GuideMirror.regions(IntegrationSuite).flatMap((_, text) => text.linesIterator.map(_.trim)).toSet
    val block   = GuideMirror.scalaBlocks(Page).filter(isIntegrationExample)
    block should have size 1
    val uncovered = block.head.linesIterator.map(_.trim).filter(_.nonEmpty).filterNot(covered.contains).toList
    uncovered should have size 2
    uncovered.foreach(line => line should startWith("assume(ollamaReady"))
  }

  it should "read the provider section the page shows" in {
    val hocon = GuideMirror
      .read(Page)
      .split("```hocon")
      .drop(1)
      .map(_.takeWhile(_ != '`'))
      .find(_.contains("ollama-test"))
      .getOrElse(fail("no ollama-test section on the page"))
    val shown = hocon.linesIterator.filterNot(_.trim.startsWith("#")).mkString("\n")
    normalised(GuideMirror.read(IntegrationConf)) should include(normalised(shown))
  }
}

object TestingWithTestkitGuideSpec {

  val Page: String = "docs/guide/testing-with-the-testkit.md"

  /**
   * The integration test of the page ("Integration tests against a local model") runs in `modules/it` under
   * `@Ollama` (`sbt testOllama`), so it is checked against that suite's [[GuideMirror]] regions, and its
   * configuration against the module's application.conf, rather than against the specs below.
   */
  val IntegrationSuite: String = "modules/it/src/test/scala/org/llm4s/testkit/guide/LLMIntegrationSpec.scala"
  val IntegrationConf: String  = "modules/it/src/test/resources/application.conf"

  def isIntegrationExample(block: String): Boolean = block.contains("class LLMIntegrationSpec")

  /** The specs outside this module whose code the page also shows, relative to the checkout's root. */
  val otherSpecs: Seq[String] = Seq(
    "modules/llm4s-effect/src/test/scala/org/llm4s/effect/cats/ScriptedAgentIOSpec.scala",
    "modules/llm4s-zio/src/test/scala/org/llm4s/zio/ScriptedAgentZSpec.scala",
    "modules/llm4s-pekko/src/test/scala/org/llm4s/pekko/ScriptedAgentPekkoSpec.scala",
    "modules/samples/src/test/scala/org/llm4s/samples/guides/TestkitMUnitSuite.scala",
    "modules/samples/src/test/scala/org/llm4s/samples/guides/TestkitMUnitCatsEffectSuite.scala",
    "modules/samples/src/test/scala/org/llm4s/samples/guides/TestkitWeaverSuite.scala",
    "modules/samples/src/test/scala/org/llm4s/samples/guides/TestkitZioSpec.scala",
    "modules/testkit/src/test/scala/org/llm4s/testkit/guides/CassetteGuideSpec.scala",
    "modules/testkit-scalatest/src/test/scala/org/llm4s/testkit/scalatest/TestkitMatchersScalaTestGuideSpec.scala",
    "modules/testkit-munit/src/test/scala/org/llm4s/testkit/munit/TestkitMatchersMUnitGuideSuite.scala"
  )

  final case class Temperature(city: String, celsius: Double) derives ReadWriter

  val temperatureTool: Result[ToolFunction[Temperature]] =
    ToolBuilder[Temperature](
      "get_temperature",
      "Current temperature in a city, in Celsius.",
      Schema
        .`object`[Map[String, Any]]("Parameters")
        .withProperty(Schema.property("city", Schema.string("City name")))
    ).withHandler(params => params.getString("city").map(city => Temperature(city, 21.0))).build()

  def packingAdvice(client: LLMClient, city: String): Result[String] =
    for {
      tool     <- temperatureTool
      registry <- ToolRegistry.of(Seq(tool))
      agent    <- Agent.builder("packing-assistant", client).withTools(registry).build()
      run      <- agent.run(s"What should I pack for $city today?")
      answer   <- run.answer.toRight(ProcessingError("packing-advice", s"the run did not complete: ${run.status}"))
    } yield answer

  val temperatureSchema: ObjectSchema[Temperature] = ObjectSchema[Temperature](
    "A temperature reading",
    Seq(
      PropertyDefinition("city", StringSchema("City name")),
      PropertyDefinition("celsius", NumberSchema("Degrees Celsius"))
    )
  )

  def providerError(error: LLMError): LLMError = error match {
    case GraphError.NodeFailed(_, _, cause) => cause
    case other                              => other
  }

  /** The lines of `text` with their indentation and blank lines removed, joined: how blocks and the spec are compared. */
  def normalised(text: String): String =
    text.linesIterator.map(_.trim).filter(_.nonEmpty).mkString("\n")

  /** The `scala` blocks of a Markdown page. */
  def scalaBlocks(page: String): List[String] = {
    val Fence = "^```scala\\s*$".r
    val lines = page.linesIterator.toList
    def loop(rest: List[String], acc: List[String]): List[String] = rest match {
      case Nil => acc.reverse
      case line :: tail if Fence.findFirstIn(line).isDefined =>
        val (body, after) = tail.span(!_.startsWith("```"))
        loop(after.drop(1), body.mkString("\n") :: acc)
      case _ :: tail => loop(tail, acc)
    }
    loop(lines, Nil)
  }

  def read(path: Path): String = new String(Files.readAllBytes(path), StandardCharsets.UTF_8)

  /** The checkout's root: the nearest parent of the working directory that holds `docs/guide`. */
  def repositoryRoot: Option[Path] = {
    @tailrec def up(dir: Path): Option[Path] =
      if (Files.isDirectory(dir.resolve("docs/guide"))) Some(dir)
      else
        Option(dir.getParent) match {
          case Some(parent) => up(parent)
          case None         => None
        }
    up(Paths.get("").toAbsolutePath)
  }
}
