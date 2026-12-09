package org.llm4s.eval.agent

import org.llm4s.agent.{ AgentStatus, Suspension }
import org.llm4s.eval.CanonicalJson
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

  private val outcome = AgentOutcome(
    answer = Some("5"),
    status = OutcomeStatus.Completed,
    toolCalls = Vector(
      CalledTool("add", ujson.Obj("b" -> 3, "a" -> 2), "calc", 0, Some(true)),
      CalledTool("lookup", ujson.Obj(), "calc", 0, Some(false)),
      CalledTool("send_email", ujson.Null, "mailer", 1, None)
    ),
    steps = 3,
    tokens = AgentTokens(input = 22, output = 3, thinking = 7)
  )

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

  "AgentOutcome" should "be written with its five fields, calls with agent, depth and result and no id, and tokens" in {
    text(outcome) shouldBe
      """{"answer":"5","status":"Completed","steps":3,"tokens":{"input":22,"output":3,"thinking":7},"toolCalls":[""" +
      """{"agent":"calc","arguments":{"a":2,"b":3},"depth":0,"name":"add","succeeded":true},""" +
      """{"agent":"calc","arguments":{},"depth":0,"name":"lookup","succeeded":false},""" +
      """{"agent":"mailer","arguments":null,"depth":1,"name":"send_email","succeeded":null}]}"""
  }

  it should "write no answer as null and a block as {\"blocked\": ...}" in {
    text(AgentOutcome(None, OutcomeStatus.Blocked("LengthCheck"))) shouldBe
      """{"answer":null,"status":{"blocked":"LengthCheck"},"steps":0,"tokens":{"input":0,"output":0,"thinking":0},""" +
      """"toolCalls":[]}"""
  }

  it should "read back as written" in {
    Seq(
      outcome,
      AgentOutcome(None, OutcomeStatus.Blocked("x")),
      outcome.withStatus(OutcomeStatus.Suspended).withAnswer(None)
    )
      .foreach(o => upickle.default.read[AgentOutcome](upickle.default.write(o)) shouldBe o)
  }

  it should "refuse a missing field, a bad count, and a call with no name, agent, depth or result flag" in {
    val good                                   = ujson.read(text(outcome)).obj
    def without(key: String)                   = ujson.Obj.from(good.view.filterKeys(_ != key))
    def withField(key: String, v: ujson.Value) = { val o = ujson.Obj.from(good); o(key) = v; o }
    Seq(
      without("answer"),
      without("status"),
      without("steps"),
      without("toolCalls"),
      without("tokens"),
      withField("steps", -1),
      withField("steps", 1.5),
      withField("answer", 3),
      withField("toolCalls", ujson.Arr(ujson.Obj("arguments" -> ujson.Obj()))),
      withField("tokens", ujson.Obj("input" -> -1, "output" -> 0, "thinking" -> 0)),
      withField("tokens", ujson.Obj("input" -> 1, "output" -> 0)),
      withField(
        "toolCalls",
        ujson.Arr(
          ujson.Obj("arguments" -> ujson.Obj(), "name" -> "a", "agent" -> "x", "depth" -> -1, "succeeded" -> true)
        )
      ),
      withField(
        "toolCalls",
        ujson.Arr(
          ujson.Obj("arguments" -> ujson.Obj(), "name" -> "a", "agent" -> "x", "depth" -> 0, "succeeded" -> "yes")
        )
      ),
      withField(
        "toolCalls",
        ujson.Arr(ujson.Obj("arguments" -> ujson.Obj(), "name" -> "a", "depth" -> 0, "succeeded" -> true))
      )
    ).foreach(json => withClue(json.render())(Try(upickle.default.read[AgentOutcome](json)).isFailure shouldBe true))
  }
}
