package org.llm4s.agent.a2a

import org.llm4s.agent.{ AgentFixture, CompletionFixture, ScriptedLLMClient }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration.DurationInt

class A2aAgentCardSpec extends AnyFlatSpec with Matchers:

  import A2aTestSupport.card

  "An agent card" should "be written as A2A 1.0 JSON: one JSON-RPC interface, streaming, no push" in {
    val json = card
      .withProvider(A2aProvider("Example", "https://example.com"))
      .withDocumentationUrl("https://example.com/docs")
      .withIconUrl("https://example.com/icon.png")
      .toJson

    json("name").str shouldBe "Helper"
    json("description").str shouldBe "Answers questions"
    json("version").str shouldBe "1.0.0"
    json("supportedInterfaces").arr.toVector shouldBe Vector(
      ujson.Obj(
        "url"             -> "https://agents.example.com/a2a",
        "protocolBinding" -> "JSONRPC",
        "protocolVersion" -> "1.0"
      )
    )
    json("capabilities") shouldBe ujson.Obj(
      "streaming"         -> true,
      "pushNotifications" -> false,
      "extendedAgentCard" -> false
    )
    json("defaultInputModes").arr.map(_.str).toVector shouldBe Vector("text/plain", "application/json")
    json("defaultOutputModes").arr.map(_.str).toVector shouldBe Vector("text/plain", "application/json")
    json("skills")(0) shouldBe ujson.Obj(
      "id"          -> "answer",
      "name"        -> "Answer",
      "description" -> "Answers a question",
      "tags"        -> ujson.Arr("qa"),
      "examples"    -> ujson.Arr("What is A2A?")
    )
    json("provider") shouldBe ujson.Obj("organization" -> "Example", "url" -> "https://example.com")
    json("documentationUrl").str shouldBe "https://example.com/docs"
    json("iconUrl").str shouldBe "https://example.com/icon.png"
  }

  it should "leave out the optional fields it was not given" in {
    val json = A2aAgentCard("a", "b", "http://localhost:8080/a2a").toJson
    json.obj.keySet should contain noneOf ("provider", "documentationUrl", "iconUrl")
    json("skills").arr shouldBe empty
    A2aSkill("s", "S", "d").toJson.obj.contains("examples") shouldBe false
  }

  it should "be served at the well-known path" in {
    A2aAgentCard.WellKnownPath shouldBe "/.well-known/agent-card.json"
  }

  it should "list every problem that keeps it from being served" in {
    val bad = A2aAgentCard(" ", "", "ftp://x", version = "")
      .withDocumentationUrl("not a url")
      .withSkills(Vector(A2aSkill("s", "S", "d"), A2aSkill("s", "S", "d"), A2aSkill("", "T", "d")))
    val message = bad.validated.fold(_.message, _ => fail("expected a refusal"))
    message should (include("name is blank").and(include("description is blank")).and(include("version is blank")))
    message should (include("url 'ftp://x'").and(include("documentationUrl 'not a url'")))
    message should (include("skill id 's' is used 2 times").and(include("a skill has a blank id or name")))
    card.validated shouldBe Right(card)
  }

  it should "accept a host name with an underscore, and a scheme in another case" in {
    // a Docker Compose service name, for which java.net.URI gives no host
    Seq("http://agent_service:8080/a2a", "http://agent_service/a2a", "HTTPS://agents.example.com/a2a").foreach { url =>
      withClue(url)(card.withUrl(url).validated shouldBe Right(card.withUrl(url)))
    }
    Seq("http://", "http:///a2a", "http://agent_service:abc/a2a", "http://a_b:80:81/a2a", "mailto:a_b@example.com")
      .foreach(url => withClue(url)(card.withUrl(url).validated.isLeft shouldBe true))
  }

  it should "have setters that replace each field" in {
    val changed = card
      .withName("n")
      .withDescription("d")
      .withUrl("https://other.example.com")
      .withVersion("2")
      .withProvider(None)
      .withDocumentationUrl(None)
      .withIconUrl(None)
    (
      changed.name,
      changed.description,
      changed.url,
      changed.version
    ) shouldBe ("n", "d", "https://other.example.com", "2")
    val skill =
      A2aSkill("s", "S", "d").withName("N").withDescription("D").withTags(Vector("t")).withExamples(Vector("e"))
    (skill.name, skill.description, skill.tags, skill.examples) shouldBe ("N", "D", Vector("t"), Vector("e"))
    val provider = A2aProvider("o", "https://o.example").withOrganization("p").withUrl("https://p.example")
    (provider.organization, provider.url) shouldBe ("p", "https://p.example")
  }

  "A2aServer" should "refuse an invalid card and an option that is not positive" in {
    val agent = AgentFixture.plain(ScriptedLLMClient.of(CompletionFixture.simple("hi")))
    A2aServer(agent, card.withUrl("relative/path")).isLeft shouldBe true
    A2aServer(agent, card, A2aOptions(maxTasks = 0)).isLeft shouldBe true
    A2aServer(agent, card, A2aOptions(maxTasksPerTenant = 0)).isLeft shouldBe true
    A2aServer(agent, card, A2aOptions(inputTimeout = 0.seconds)).isLeft shouldBe true
    A2aServer(agent, card, A2aOptions(maxRequestChars = 0)).isLeft shouldBe true
    A2aServer(agent, card, A2aOptions.default.withMaxImmediateTasks(0)).isLeft shouldBe true
    A2aServer(agent, card).map(_.card) shouldBe Right(card)
    val options =
      A2aOptions.default.withExposeErrors(true).withMaxTasks(5).withInputTimeout(1.hour).withMaxRequestChars(9)
    (
      options.exposeErrors,
      options.maxTasks,
      options.inputTimeout,
      options.maxRequestChars
    ) shouldBe (true, 5, 1.hour, 9)
    A2aOptions.default.inputTimeout shouldBe 24.hours
  }

  "A2aSse" should "frame one JSON-RPC response per event" in {
    A2aSse.frame("""{"a":1}""") shouldBe "data: {\"a\":1}\n\n"
    A2aSse.ContentType shouldBe "text/event-stream"
  }
