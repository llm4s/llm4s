package org.llm4s.eval.agent

import org.llm4s.annotation.Experimental
import org.llm4s.error.ValidationError
import org.llm4s.eval.{ CanonicalJson, CaseContext, Score, Scorer, ScorerFingerprint, ScorerKind, ScorerNames }
import org.llm4s.eval.dataset.Example
import org.llm4s.types.Result

/**
 * How [[Trajectory.calledTools]] compares the tools an agent called with the ones expected.
 *
 * The order of the calls is the order of the run's assistant messages, and within one message (one step) the order
 * the provider listed its calls in. A model that makes several calls in one step may list them in any order, so
 * `InOrder` and `Exact` across calls made in the same step can pass on one run and fail on the next: expect an order
 * only between calls of different steps, or use `AnyOrder`.
 */
@Experimental
enum ToolOrder {

  /** The expected calls in this order, other calls allowed before, between and after them. */
  case InOrder

  /** Exactly the expected calls, in this order, and no other. */
  case Exact

  /** Each expected call, as many times as it is listed, in any order, other calls allowed. */
  case AnyOrder
}

/**
 * Checks of an agent's trajectory: the tools it called, its steps, its tokens and how its turn ended
 * (docs/design/llm4s-eval.md, "Scorers"). Each is pass/fail, of kind `Trajectory`, and named as its Scaladoc says.
 *
 * '''Which calls a check sees.''' `calledTools` reads the run's own calls (`CalledTool.depth` 0): the trajectory
 * of the agent being evaluated, whose order is known. `neverCalled` reads every call, a delegated subagent's at any
 * depth included, since a forbidden call is forbidden whoever makes it. A call counts as called whether or not it
 * succeeded (the model chose it), unless `calledTools` is asked for `succeeded` calls only.
 *
 * '''An agent that did not complete never passes''' a check here but [[status]]. A `Blocked` outcome is an error, not
 * a fail: a block removes the turn's messages, so a forbidden call that already ran is gone from them, and nothing about
 * the trajectory can be judged. Any other outcome that is not `Completed` (`Truncated`, `StepLimitReached`,
 * `TokenLimitReached`, `Suspended`) fails, with the reason "the agent did not complete". [[status]] is the check of how
 * the turn ended, so it passes exactly when the status is the one expected, completed or not.
 *
 * Pair the other checks with `status(OutcomeStatus.Completed)`: a run a guardrail blocked is an error in them, and an
 * error is left out of a metric's mean and pass rate (it is counted under `errors`), so `status` is where the block
 * shows as a fail.
 *
 * A parameter a check cannot use (an empty list of tools, a negative limit) is an error on every case, so a mistake in
 * the scorer is never a run of passes.
 */
@Experimental
object Trajectory {

  /**
   * Passes when the agent called the `expected` tools, by name, as `order` says; a tool listed twice must be called
   * twice. Only the run's own calls count (depth 0), not a delegated subagent's. Arguments are not compared. With
   * `succeeded`, only calls whose tool succeeded count, so a call that failed is as if it were not made; by default a
   * failed call counts, since the model made it. Named `called_tools.` (`called_tools_succeeded.` with `succeeded`),
   * the order (`in_order`, `exact`, `any_order`) and the tools' names, each lowercased with every character outside
   * `[a-z0-9_.-]` replaced by `_`, joined by `.` (`called_tools.in_order.search.fetch`), or `none` for `Exact` with no
   * tool. `details` lists the run's own tools `called` (those that succeeded, with `succeeded`).
   *
   * An empty `expected` checks nothing under `InOrder` and `AnyOrder`, so it is an error on every case there; under
   * `Exact` it means "no tool call".
   */
  def calledTools[I, R](
    expected: Seq[String],
    order: ToolOrder,
    succeeded: Boolean = false
  ): Scorer[I, R, AgentOutcome] = {
    val orderName = order match {
      case ToolOrder.InOrder  => "in_order"
      case ToolOrder.Exact    => "exact"
      case ToolOrder.AnyOrder => "any_order"
    }
    val tools = if (expected.isEmpty) "none" else expected.map(ScorerNames.part).mkString(".")
    val param = ujson.Obj("expected" -> ujson.Arr.from(expected.map(ujson.Str(_))), "order" -> orderName)
    if (succeeded) param("succeeded") = ujson.True
    val prefix = if (succeeded) "called_tools_succeeded" else "called_tools"
    val usable =
      if (expected.isEmpty && order != ToolOrder.Exact)
        Left(ValidationError("expected", s"no tool to expect checks nothing under $order; use Exact for no tool call"))
      else Right(())
    new Check[I, R](s"$prefix.$orderName.$tools", version(param), usable)({ outcome =>
      val called = outcome.toolCalls
        .filter(c => c.depth == 0 && (!succeeded || c.succeeded.contains(true)))
        .map(_.name)
      val details = ujson.Obj("called" -> ujson.Arr.from(called.map(ujson.Str(_))))
      val failure = order match {
        case ToolOrder.Exact =>
          Option.when(called != expected.toVector)(
            s"expected exactly ${list(expected)}; called ${list(called)}"
          )
        case ToolOrder.AnyOrder => missing(expected, called).map(m => s"missing: ${list(m)}")
        case ToolOrder.InOrder =>
          missing(expected, called)
            .map(m => s"missing: ${list(m)}")
            .orElse(
              Option.when(!inOrder(expected, called))(
                s"not in order: expected ${list(expected)}; called ${list(called)}"
              )
            )
      }
      (failure, details)
    })
  }

  /**
   * Passes when no agent of the run called any of the `forbidden` tools, by name: the run's own calls and every delegated
   * subagent's, whether the call succeeded or not. Named `never_called.` and the tools' names,
   * sorted and joined by `.`. An empty set checks nothing, so it is an error on every case. `details` lists the tools
   * `called`.
   */
  def neverCalled[I, R](forbidden: Set[String]): Scorer[I, R, AgentOutcome] = {
    val sorted = forbidden.toVector.sorted
    val param  = ujson.Arr.from(sorted.map(ujson.Str(_)))
    val usable =
      if (forbidden.isEmpty) Left(ValidationError("forbidden", "no forbidden tool checks nothing")) else Right(())
    val name = s"never_called.${if (sorted.isEmpty) "none" else sorted.map(ScorerNames.part).mkString(".")}"
    new Check[I, R](name, version(param), usable)({ outcome =>
      val called = outcome.toolCalls.map(_.name)
      val hits   = called.filter(forbidden).distinct
      (
        Option.when(hits.nonEmpty)(s"called: ${list(hits)}"),
        ujson.Obj("called" -> ujson.Arr.from(called.map(ujson.Str(_))))
      )
    })
  }

  /** Passes when the run took at most `n` steps (model turns in its own thread, not a subagent's). Named `max_steps.<n>`; `details` has the `steps`. */
  def maxSteps[I, R](n: Int): Scorer[I, R, AgentOutcome] =
    new Check[I, R](s"max_steps.$n", version(ujson.Num(n.toDouble)), limit("n", n.toLong))({ outcome =>
      (Option.when(outcome.steps > n)(s"${outcome.steps} steps, over $n"), ujson.Obj("steps" -> outcome.steps))
    })

  /**
   * Passes when the run used at most `n` tokens, input and output, as `RunBudgets.maxTokens` counts them, from the
   * outcome's `tokens` (subagents included). Named `max_tokens.<n>`; `details` has the `tokens`.
   */
  def maxTokens[I, R](n: Long): Scorer[I, R, AgentOutcome] =
    new Check[I, R](s"max_tokens.$n", version(ujson.Num(n.toDouble)), limit("n", n))({ outcome =>
      val tokens = outcome.tokens.input + outcome.tokens.output
      (Option.when(tokens > n)(s"$tokens tokens, over $n"), ujson.Obj("tokens" -> ujson.Num(tokens.toDouble)))
    })

  /**
   * Passes when the turn ended `expected`, completed or not: the one check here that can pass an agent that did not
   * complete, when that is what is expected (a guardrail that should block, a budget that should stop it). Named
   * `status.` and the status in snake case (`status.completed`, `status.step_limit_reached`, `status.blocked.<guardrail>`);
   * `details` has the `status` as the record writes it.
   */
  def status[I, R](expected: OutcomeStatus): Scorer[I, R, AgentOutcome] = {
    val part = expected match {
      case OutcomeStatus.Blocked(g) => s"blocked.${ScorerNames.part(g)}"
      case other                    => ScorerNames.part(other.toString.replaceAll("([a-z])([A-Z])", "$1_$2"))
    }
    val json = OutcomeStatus.toJson(expected)
    new Outcomes[I, R](s"status.$part", version(json))((outcome, _) =>
      Right(
        (if (outcome.status == expected) Score.pass()
         else
           Score.fail(
             Some(s"the status is ${OutcomeStatus.label(outcome.status)}, not ${OutcomeStatus.label(expected)}")
           ))
          .withDetails(ujson.Obj("status" -> OutcomeStatus.toJson(outcome.status)))
      )
    )
  }

  /**
   * `scorer` on the agent's answer, when the turn completed; a turn that did not complete (blocked, cut off, out of
   * steps or tokens, suspended) has no answer and fails, rather than having an empty answer scored, which a reference of
   * `""` or a lenient judge could pass. Keeps `scorer`'s name, kind and fingerprint, as `Scorer.on` does, and like it is
   * never cached. Prefer it to `scorer.on[AgentOutcome](_.answer.getOrElse(""))`.
   */
  def onAnswer[I, R](scorer: Scorer[I, R, String]): Scorer[I, R, AgentOutcome] = new Scorer[I, R, AgentOutcome] {
    def name: String                                 = scorer.name
    def kind: ScorerKind                             = scorer.kind
    def fingerprint: ScorerFingerprint               = scorer.fingerprint
    def named(n: String): Scorer[I, R, AgentOutcome] = onAnswer(scorer.named(n))
    def score(example: Example[I, R], output: AgentOutcome, context: CaseContext): Result[Score] =
      (output.status, output.answer) match {
        case (OutcomeStatus.Completed, Some(answer)) => scorer.score(example, answer, context)
        case (OutcomeStatus.Completed, None) =>
          Left(ValidationError("outcome", "a completed outcome with no answer"))
        case (other, _) => Right(notCompleted(other))
      }
  }

  private def notCompleted(status: OutcomeStatus): Score =
    Score.fail(Some(s"the agent did not complete: ${OutcomeStatus.label(status)}"))

  private def list(names: Seq[String]): String = if (names.isEmpty) "no tool" else names.mkString(", ")

  private def version(param: ujson.Value): String = ScorerNames.version(CanonicalJson.write(param))

  private def limit(field: String, n: Long): Result[Unit] =
    if (n < 0) Left(ValidationError(field, s"a limit is at least 0, but was $n")) else Right(())

  /** The expected calls `called` lacks, each as often as it is short, in the order expected; `None` when none. */
  private def missing(expected: Seq[String], called: Seq[String]): Option[Vector[String]] = {
    val have = called.groupMapReduce(identity)(_ => 1)(_ + _)
    val short = expected
      .foldLeft((have, Vector.empty[String])) { case ((left, out), tool) =>
        left.getOrElse(tool, 0) match {
          case 0 => (left, out :+ tool)
          case k => (left.updated(tool, k - 1), out)
        }
      }
      ._2
    Option.when(short.nonEmpty)(short)
  }

  /** Whether `expected` is a subsequence of `called`. */
  private def inOrder(expected: Seq[String], called: Seq[String]): Boolean = {
    val it = called.iterator
    expected.forall(tool => it.exists(_ == tool))
  }

  /** A scorer of kind `Trajectory` over the whole outcome; `usable` refuses a parameter on every case. */
  private class Outcomes[I, R](val name: String, version: String, usable: Result[Unit] = Right(()))(
    check: (AgentOutcome, Example[I, R]) => Result[Score]
  ) extends Scorer[I, R, AgentOutcome] {
    val kind: ScorerKind                             = ScorerKind.Trajectory
    val fingerprint: ScorerFingerprint               = ScorerFingerprint(name, version)
    def named(n: String): Scorer[I, R, AgentOutcome] = new Outcomes[I, R](n, version, usable)(check)
    def score(example: Example[I, R], output: AgentOutcome, context: CaseContext): Result[Score] =
      usable.flatMap(_ => check(output, example))
  }

  /**
   * A pass/fail check of a completed run: `failure` gives why it fails (or `None`) and its details. An outcome that did
   * not complete is an error when `Blocked`, and a fail otherwise.
   */
  private class Check[I, R](name: String, version: String, usable: Result[Unit])(
    failure: AgentOutcome => (Option[String], ujson.Obj)
  ) extends Outcomes[I, R](name, version, usable)((outcome, _) =>
        outcome.status match {
          case OutcomeStatus.Completed =>
            val (why, details) = failure(outcome)
            Right(why.fold(Score.pass())(w => Score.fail(Some(w))).withDetails(details))
          case OutcomeStatus.Blocked(guardrail) =>
            Left(
              ValidationError(
                "outcome",
                s"the turn was blocked by $guardrail, which removes its tool calls, so its trajectory cannot be checked"
              )
            )
          case other => Right(notCompleted(other))
        }
      ) {
    override def named(n: String): Scorer[I, R, AgentOutcome] = new Check[I, R](n, version, usable)(failure)
  }
}
