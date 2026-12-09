package org.llm4s.eval.agent

import org.llm4s.agent.{ AgentStatus, Suspension }
import org.llm4s.eval.CanonicalJson
import org.llm4s.llmconnect.model.{ ModelUsage, UsageSummary }
import org.llm4s.types.ProviderModelTypes.ModelName
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.util.Try

/**
 * `OutcomeStatus` and `AgentOutcome` as run-record format 1 writes them (docs/design/llm4s-eval.md, "Targets": "the case's
 * name as a string; Blocked as {"blocked": "<guardrail>"}"; RFC 0013, item 3). The expected text is written from that
 * sentence and the record's canonical encoding, not from the writer's output.
 */
class AgentOutcomeSpec extends AnyFlatSpec with Matchers with EitherValues {

  private def text[A: upickle.default.Writer](a: A): String = CanonicalJson.write(CanonicalJson.writeJs(a))

  private val usage = UsageSummary(
    requestCount = 2,
    inputTokens = 22,
    outputTokens = 3,
    byModel = Map(ModelName("m") -> ModelUsage(requestCount = 2, inputTokens = 22, outputTokens = 3))
  )

  private val outcome = AgentOutcome(
    answer = Some("5"),
    status = OutcomeStatus.Completed,
    toolCalls =
      Vector(CalledTool("add", ujson.Obj("b" -> 3, "a" -> 2)), CalledTool("add", ujson.Obj("a" -> 5, "b" -> 0))),
    steps = 3,
    usage = usage
  )

  private val usageText =
    """{"byModel":{"m":{"cacheCreationTokens":0,"cachedTokens":0,"inputTokens":22,"outputTokens":3,"requestCount":2,""" +
      """"thinkingTokens":0,"totalCost":"0"}},"cacheCreationTokens":0,"cachedTokens":0,"inputTokens":22,""" +
      """"outputTokens":3,"requestCount":2,"thinkingTokens":0,"totalCost":"0"}"""

  "OutcomeStatus" should "be written as its case's name, and Blocked as {\"blocked\": <guardrail>}" in {
    text[OutcomeStatus](OutcomeStatus.Completed) shouldBe "\"Completed\""
    text[OutcomeStatus](OutcomeStatus.Truncated) shouldBe "\"Truncated\""
    text[OutcomeStatus](OutcomeStatus.StepLimitReached) shouldBe "\"StepLimitReached\""
    text[OutcomeStatus](OutcomeStatus.TokenLimitReached) shouldBe "\"TokenLimitReached\""
    text[OutcomeStatus](OutcomeStatus.Suspended) shouldBe "\"Suspended\""
    text[OutcomeStatus](OutcomeStatus.Blocked("pii-filter")) shouldBe """{"blocked":"pii-filter"}"""
  }

  it should "read every status back as written" in {
    val all = Seq(
      OutcomeStatus.Completed,
      OutcomeStatus.Truncated,
      OutcomeStatus.StepLimitReached,
      OutcomeStatus.TokenLimitReached,
      OutcomeStatus.Suspended,
      OutcomeStatus.Blocked("pii-filter")
    )
    all.foreach(s => upickle.default.read[OutcomeStatus](upickle.default.write(s)) shouldBe s)
  }

  it should "refuse an unknown name, a blocked guardrail that is not a string, and any other shape" in {
    Seq("\"Done\"", "\"completed\"", """{"blocked":1}""", """{"blocked":"a","why":"b"}""", "1", "null").foreach {
      json => withClue(json)(Try(upickle.default.read[OutcomeStatus](json)).isFailure shouldBe true)
    }
  }

  it should "drop every payload of AgentStatus: the answer, the guardrail's reason and the suspension" in {
    OutcomeStatus.of(AgentStatus.Completed("4")) shouldBe OutcomeStatus.Completed
    OutcomeStatus.of(AgentStatus.Truncated("par")) shouldBe OutcomeStatus.Truncated
    OutcomeStatus.of(AgentStatus.StepLimitReached) shouldBe OutcomeStatus.StepLimitReached
    OutcomeStatus.of(AgentStatus.TokenLimitReached) shouldBe OutcomeStatus.TokenLimitReached
    OutcomeStatus.of(AgentStatus.Suspended(Suspension())) shouldBe OutcomeStatus.Suspended
    OutcomeStatus.of(AgentStatus.Blocked("pii", Some("it quoted a card number"))) shouldBe OutcomeStatus.Blocked("pii")
  }

  "AgentOutcome" should "be written with its five fields, calls without ids, and usage as the record's cost writes it" in {
    text(outcome) shouldBe
      """{"answer":"5","status":"Completed","steps":3,"toolCalls":[{"arguments":{"a":2,"b":3},"name":"add"},""" +
      """{"arguments":{"a":5,"b":0},"name":"add"}],"usage":""" + usageText + "}"
  }

  it should "write no answer as null and a block as {\"blocked\": ...}" in {
    text(AgentOutcome(None, OutcomeStatus.Blocked("LengthCheck"))) shouldBe
      """{"answer":null,"status":{"blocked":"LengthCheck"},"steps":0,"toolCalls":[],"usage":""" +
      """{"byModel":{},"cacheCreationTokens":0,"cachedTokens":0,"inputTokens":0,"outputTokens":0,"requestCount":0,""" +
      """"thinkingTokens":0,"totalCost":"0"}}"""
  }

  it should "read back as written" in {
    Seq(
      outcome,
      AgentOutcome(None, OutcomeStatus.Blocked("x")),
      outcome.withStatus(OutcomeStatus.Suspended).withAnswer(None)
    )
      .foreach(o => upickle.default.read[AgentOutcome](upickle.default.write(o)) shouldBe o)
  }

  it should "refuse a missing field, a negative or fractional step count, and a call with no name" in {
    val good                                   = ujson.read(text(outcome)).obj
    def without(key: String)                   = ujson.Obj.from(good.view.filterKeys(_ != key))
    def withField(key: String, v: ujson.Value) = { val o = ujson.Obj.from(good); o(key) = v; o }
    Seq(
      without("answer"),
      without("status"),
      without("steps"),
      without("toolCalls"),
      without("usage"),
      withField("steps", -1),
      withField("steps", 1.5),
      withField("answer", 3),
      withField("toolCalls", ujson.Arr(ujson.Obj("arguments" -> ujson.Obj()))),
      withField("usage", ujson.Obj("requestCount" -> -1))
    ).foreach(json => withClue(json.render())(Try(upickle.default.read[AgentOutcome](json)).isFailure shouldBe true))
  }
}
