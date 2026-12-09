package org.llm4s.eval.agent

import org.llm4s.eval.{ CaseContext, Score, Scorer, ScorerKind, Scorers }
import org.llm4s.eval.dataset.{ Example, ExampleId }
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * The trajectory scorers (docs/design/llm4s-eval.md, "Scorers": `calledTools(expected, order)` with `ToolOrder.InOrder |
 * Exact | AnyOrder`, `neverCalled`, `maxSteps`, `maxTokens`, `status`; a `Blocked` outcome is an error for the tool-call
 * checks and `maxSteps`). Two invariants are swept at the end: an outcome that did not complete never passes (but for
 * `status`, which checks exactly that), and a trajectory check never passes by doing less than expected.
 */
class TrajectorySpec extends AnyFlatSpec with Matchers with EitherValues {

  private type S = Scorer[String, String, AgentOutcome]

  private val example = Example(ExampleId("e"), "q", Some("Paris"))
  private val context = CaseContext(ExampleId("e"))

  private def completed(calls: String*): AgentOutcome =
    AgentOutcome(Some("Paris"), OutcomeStatus.Completed, calls.map(CalledTool(_)).toVector, steps = calls.size + 1)

  private def score(scorer: S, outcome: AgentOutcome, ex: Example[String, String] = example): Result[Score] =
    scorer.score(ex, outcome, context)

  private def passes(scorer: S, outcome: AgentOutcome): Boolean = score(scorer, outcome).value.passed.contains(true)

  private def reason(scorer: S, outcome: AgentOutcome): String = score(scorer, outcome).value.reason.getOrElse("")

  private def called(expected: Seq[String], order: ToolOrder): S =
    Trajectory.calledTools[String, String](expected, order)

  private val notCompleted = Seq(
    OutcomeStatus.Truncated,
    OutcomeStatus.StepLimitReached,
    OutcomeStatus.TokenLimitReached,
    OutcomeStatus.Suspended,
    OutcomeStatus.Blocked("guard")
  )

  /** Every check but `status`, each set so the trajectory below passes it when the run completes. */
  private val checks: Seq[S] = Seq(
    called(Seq("search"), ToolOrder.InOrder),
    called(Seq("search"), ToolOrder.Exact),
    called(Seq("search"), ToolOrder.AnyOrder),
    Trajectory.neverCalled[String, String](Set("delete")),
    Trajectory.maxSteps[String, String](10),
    Trajectory.maxTokens[String, String](1000),
    Trajectory.onAnswer(Scorers.contains[String, String]("")),
    Trajectory.onAnswer(Scorers.exactMatch[String])
  )

  // ---- calledTools ----

  "calledTools InOrder" should "pass the expected calls in order, with other calls around and between them" in {
    val s = called(Seq("search", "answer"), ToolOrder.InOrder)
    passes(s, completed("search", "answer")) shouldBe true
    passes(s, completed("plan", "search", "fetch", "answer", "log")) shouldBe true
  }

  it should "fail calls out of order, naming both orders" in {
    val s = called(Seq("search", "answer"), ToolOrder.InOrder)
    passes(s, completed("answer", "search")) shouldBe false
    reason(s, completed("answer", "search")) shouldBe "not in order: expected search, answer; called answer, search"
  }

  it should "fail a missing call, naming it" in {
    val s = called(Seq("search", "answer"), ToolOrder.InOrder)
    passes(s, completed("search")) shouldBe false
    reason(s, completed("search")) shouldBe "missing: answer"
    reason(s, completed()) shouldBe "missing: search, answer"
  }

  it should "need a tool listed twice to be called twice" in {
    val s = called(Seq("search", "search"), ToolOrder.InOrder)
    reason(s, completed("search")) shouldBe "missing: search"
    passes(s, completed("search", "fetch", "search")) shouldBe true
  }

  it should "be an error on every case when nothing is expected, since it would check nothing" in {
    score(called(Nil, ToolOrder.InOrder), completed("x")).left.value.message should include("checks nothing")
    score(called(Nil, ToolOrder.AnyOrder), completed()).left.value.message should include("checks nothing")
  }

  "calledTools Exact" should "pass exactly the expected calls in order and nothing else" in {
    passes(called(Seq("a", "b"), ToolOrder.Exact), completed("a", "b")) shouldBe true
  }

  it should "fail an extra call, a repeated call, a missing call and another order" in {
    val s = called(Seq("a", "b"), ToolOrder.Exact)
    Seq(completed("a", "b", "c"), completed("a", "a", "b"), completed("a"), completed("b", "a")).foreach { o =>
      withClue(o.toolCalls)(passes(s, o) shouldBe false)
    }
    reason(s, completed("a", "b", "c")) shouldBe "expected exactly a, b; called a, b, c"
  }

  it should "with nothing expected, pass a run with no tool call and fail one with any" in {
    val s = called(Nil, ToolOrder.Exact)
    s.name shouldBe "called_tools.exact.none"
    passes(s, completed()) shouldBe true
    reason(s, completed("x")) shouldBe "expected exactly no tool; called x"
  }

  "calledTools AnyOrder" should "pass the expected calls in any order, with extra calls" in {
    val s = called(Seq("a", "b"), ToolOrder.AnyOrder)
    passes(s, completed("b", "a")) shouldBe true
    passes(s, completed("b", "c", "a")) shouldBe true
  }

  it should "fail a missing call, and count repeats" in {
    reason(called(Seq("a", "b"), ToolOrder.AnyOrder), completed("a")) shouldBe "missing: b"
    reason(called(Seq("a", "a"), ToolOrder.AnyOrder), completed("a")) shouldBe "missing: a"
    passes(called(Seq("a", "a"), ToolOrder.AnyOrder), completed("a", "b", "a")) shouldBe true
  }

  "calledTools" should "list the tools called in its details, and compare names only, not arguments" in {
    val o = completed("search").withToolCalls(Vector(CalledTool("search", ujson.Obj("q" -> "anything"))))
    val s = score(called(Seq("search"), ToolOrder.Exact), o).value
    s.passed shouldBe Some(true)
    s.value shouldBe 1.0
    s.details shouldBe ujson.Obj("called" -> ujson.Arr("search"))
  }

  it should "be named for its order and tools, and pin both in its version" in {
    val s = called(Seq("Search", "fetch page"), ToolOrder.InOrder)
    s.name shouldBe "called_tools.in_order.search.fetch_page"
    s.kind shouldBe ScorerKind.Trajectory
    called(Seq("a"), ToolOrder.AnyOrder).name shouldBe "called_tools.any_order.a"
    val versions = Seq(
      called(Seq("a", "b"), ToolOrder.InOrder),
      called(Seq("a", "b"), ToolOrder.Exact),
      called(Seq("b", "a"), ToolOrder.InOrder),
      called(Seq("A", "b"), ToolOrder.InOrder)
    ).map(_.fingerprint.version)
    versions.distinct should have size 4
  }

  it should "keep its version under another name, which becomes the fingerprint's name" in {
    val s       = called(Seq("a"), ToolOrder.InOrder)
    val renamed = s.named("uses_a")
    renamed.name shouldBe "uses_a"
    renamed.fingerprint.name shouldBe "uses_a"
    renamed.fingerprint.version shouldBe s.fingerprint.version
    passes(renamed, completed("a")) shouldBe true
    passes(renamed, completed()) shouldBe false
  }

  "calledTools" should "read the run's own calls only, not a delegated subagent's" in {
    val o = completed("task").withToolCalls(
      Vector(CalledTool("task", agent = "lead"), CalledTool("search", agent = "researcher", depth = 1))
    )
    passes(called(Seq("task"), ToolOrder.Exact), o) shouldBe true
    reason(called(Seq("search"), ToolOrder.AnyOrder), o) shouldBe "missing: search"
    score(called(Seq("task"), ToolOrder.Exact), o).value.details shouldBe ujson.Obj("called" -> ujson.Arr("task"))
  }

  it should "count a call that failed, or has no result, as called by default" in {
    val o = completed().withToolCalls(
      Vector(CalledTool("search", succeeded = Some(false)), CalledTool("fetch", succeeded = None))
    )
    passes(called(Seq("search", "fetch"), ToolOrder.Exact), o) shouldBe true
  }

  it should "with succeeded, count only calls whose tool succeeded, under its own name and version" in {
    val o = completed().withToolCalls(
      Vector(CalledTool("search", succeeded = Some(false)), CalledTool("search"), CalledTool("fetch", succeeded = None))
    )
    val s = Trajectory.calledTools[String, String](Seq("search", "fetch"), ToolOrder.InOrder, succeeded = true)
    s.name shouldBe "called_tools_succeeded.in_order.search.fetch"
    s.fingerprint.version should not be called(Seq("search", "fetch"), ToolOrder.InOrder).fingerprint.version
    reason(s, o) shouldBe "missing: fetch"
    passes(Trajectory.calledTools[String, String](Seq("search"), ToolOrder.Exact, succeeded = true), o) shouldBe true
  }

  // ---- neverCalled ----

  "neverCalled" should "pass a run that called none of the forbidden tools, and fail one that called any" in {
    val s = Trajectory.neverCalled[String, String](Set("delete", "drop"))
    s.name shouldBe "never_called.delete.drop"
    passes(s, completed("search")) shouldBe true
    passes(s, completed()) shouldBe true
    reason(s, completed("search", "drop", "drop")) shouldBe "called: drop"
  }

  it should "see every call, a delegated subagent's at any depth and one that failed included" in {
    val s = Trajectory.neverCalled[String, String](Set("send_email"))
    val o = completed().withToolCalls(
      Vector(
        CalledTool("task", agent = "lead"),
        CalledTool("send_email", agent = "mailer", depth = 2, succeeded = Some(false))
      )
    )
    reason(s, o) shouldBe "called: send_email"
  }

  it should "be an error on every case with nothing forbidden" in {
    score(Trajectory.neverCalled[String, String](Set.empty), completed()).isLeft shouldBe true
  }

  // The design's reason for the Blocked rule: an output block removes the turn's tool calls, so a forbidden call that
  // already ran is gone from the outcome; read as "no call", it would pass.
  it should "score a Blocked outcome as an error, though it lists no call" in {
    val blocked = AgentOutcome(None, OutcomeStatus.Blocked("no-answers"))
    score(Trajectory.neverCalled[String, String](Set("delete")), blocked).left.value.message should include(
      "blocked by no-answers"
    )
  }

  // ---- maxSteps, maxTokens ----

  "maxSteps" should "pass at most n steps and fail more, naming both" in {
    val s = Trajectory.maxSteps[String, String](3)
    s.name shouldBe "max_steps.3"
    passes(s, completed().withSteps(3)) shouldBe true
    reason(s, completed().withSteps(4)) shouldBe "4 steps, over 3"
    score(s, completed().withSteps(4)).value.details shouldBe ujson.Obj("steps" -> 4)
  }

  it should "be an error on every case for a negative limit" in {
    score(Trajectory.maxSteps[String, String](-1), completed()).isLeft shouldBe true
  }

  "maxTokens" should "count input and output tokens, as RunBudgets does, and not thinking tokens" in {
    val o = completed().withTokens(AgentTokens(input = 100, output = 20, thinking = 50))
    passes(Trajectory.maxTokens[String, String](120), o) shouldBe true
    reason(Trajectory.maxTokens[String, String](119), o) shouldBe "120 tokens, over 119"
    Trajectory.maxTokens[String, String](119).name shouldBe "max_tokens.119"
    score(Trajectory.maxTokens[String, String](-5), o).isLeft shouldBe true
  }

  // ---- status ----

  "status" should "pass exactly the expected status, completed or not" in {
    passes(Trajectory.status(OutcomeStatus.Completed), completed()) shouldBe true
    val limit = AgentOutcome(None, OutcomeStatus.StepLimitReached)
    passes(Trajectory.status(OutcomeStatus.StepLimitReached), limit) shouldBe true
    passes(Trajectory.status(OutcomeStatus.Completed), limit) shouldBe false
    reason(Trajectory.status(OutcomeStatus.Completed), limit) shouldBe "the status is StepLimitReached, not Completed"
  }

  it should "tell guardrails apart" in {
    val blocked = AgentOutcome(None, OutcomeStatus.Blocked("pii"))
    passes(Trajectory.status(OutcomeStatus.Blocked("pii")), blocked) shouldBe true
    passes(Trajectory.status(OutcomeStatus.Blocked("tone")), blocked) shouldBe false
    passes(Trajectory.status(OutcomeStatus.Completed), blocked) shouldBe false
    reason(Trajectory.status(OutcomeStatus.Completed), blocked) shouldBe "the status is Blocked(pii), not Completed"
  }

  it should "be named for the status in snake case and give the status in its details" in {
    Trajectory.status(OutcomeStatus.Completed).name shouldBe "status.completed"
    Trajectory.status(OutcomeStatus.StepLimitReached).name shouldBe "status.step_limit_reached"
    Trajectory.status(OutcomeStatus.TokenLimitReached).name shouldBe "status.token_limit_reached"
    Trajectory.status(OutcomeStatus.Blocked("PII Filter")).name shouldBe "status.blocked.pii_filter"
    score(
      Trajectory.status(OutcomeStatus.Completed),
      AgentOutcome(None, OutcomeStatus.Blocked("x"))
    ).value.details shouldBe
      ujson.Obj("status" -> ujson.Obj("blocked" -> "x"))
  }

  // ---- onAnswer ----

  "onAnswer" should "score a completed run's answer with the scorer, under its name, kind and fingerprint" in {
    val inner = Scorers.exactMatch[String]
    val s     = Trajectory.onAnswer(inner)
    s.name shouldBe inner.name
    s.kind shouldBe inner.kind
    s.fingerprint shouldBe inner.fingerprint
    passes(s, completed()) shouldBe true
    passes(s, completed().withAnswer("Rome")) shouldBe false
    s.named("answer_exact").name shouldBe "answer_exact"
  }

  it should "fail a run that did not complete, rather than score an empty answer a lenient check would pass" in {
    val emptyRef = Example(ExampleId("e"), "q", Some(""))
    val s        = Trajectory.onAnswer(Scorers.exactMatch[String])
    // what the design's `.on(_.answer.getOrElse(""))` does: an agent that stopped passes against an empty reference
    Scorers
      .exactMatch[String]
      .on[AgentOutcome](_.answer.getOrElse(""))
      .score(emptyRef, AgentOutcome(None, OutcomeStatus.StepLimitReached), context)
      .value
      .passed shouldBe Some(true)
    val o = score(s, AgentOutcome(None, OutcomeStatus.StepLimitReached), emptyRef).value
    o.passed shouldBe Some(false)
    o.value shouldBe 0.0
    o.reason shouldBe Some("the agent did not complete: StepLimitReached")
    score(s, AgentOutcome(None, OutcomeStatus.Blocked("pii")), emptyRef).value.reason shouldBe
      Some("the agent did not complete: Blocked(pii)")
  }

  it should "be an error for a completed outcome with no answer, which AgentTarget never gives" in {
    score(Trajectory.onAnswer(Scorers.exactMatch[String]), completed().withAnswer(None)).isLeft shouldBe true
  }

  // ---- the two sweeps ----

  "Every check but status" should "pass the run when it completes (the control for the sweep below)" in {
    checks.foreach(s => withClue(s.name)(passes(s, completed("search")) shouldBe true))
  }

  it should "never pass an outcome that did not complete, whatever its trajectory" in {
    for {
      s      <- checks
      status <- notCompleted
    } withClue(s"${s.name} on $status: ") {
      val o = completed("search").withStatus(status).withAnswer(None)
      score(s, o) match {
        case Left(_) => status shouldBe a[OutcomeStatus.Blocked] // an error only for a block
        case Right(r) =>
          r.passed shouldBe Some(false)
          r.value shouldBe 0.0
          r.reason.get should startWith("the agent did not complete")
      }
    }
  }

  it should "score a Blocked outcome as an error in every trajectory check, and as a fail in onAnswer" in {
    val blocked = AgentOutcome(None, OutcomeStatus.Blocked("guard"))
    checks.foreach { s =>
      withClue(s.name) {
        if (s.kind == ScorerKind.Trajectory) score(s, blocked).isLeft shouldBe true
        else score(s, blocked).value.passed shouldBe Some(false)
      }
    }
  }

  "calledTools" should "never pass by doing less: removing any one call from a passing run fails it, in every order" in {
    val expected = Seq("search", "fetch", "search")
    ToolOrder.values.foreach { order =>
      val s = called(expected, order)
      withClue(order) {
        passes(s, completed(expected*)) shouldBe true
        expected.indices.foreach(i => passes(s, completed(expected.patch(i, Nil, 1)*)) shouldBe false)
        passes(s, completed()) shouldBe false
      }
    }
  }
}
