package org.llm4s.agent.delegation

import org.llm4s.error.ValidationError
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration.*

/** [[TaskBudget]] (#3880): its setters, the positive-value rule `validated` applies, and its `toString`. */
class TaskBudgetSpec extends AnyFlatSpec with Matchers with EitherValues {

  "TaskBudget()" should "set no limit, and say so" in {
    val budget = TaskBudget()
    (budget.maxSteps, budget.timeout, budget.maxTokens, budget.maxConcurrency) shouldBe (None, None, None, None)
    budget.toString shouldBe "TaskBudget(the parent's)"
  }

  "Each setter" should "set only its own limit, and its Option overload clear it again" in {
    TaskBudget().withMaxSteps(3) shouldBe TaskBudget(maxSteps = Some(3))
    TaskBudget().withTimeout(5.seconds) shouldBe TaskBudget(timeout = Some(5.seconds))
    TaskBudget().withMaxTokens(70L) shouldBe TaskBudget(maxTokens = Some(70L))
    TaskBudget().withMaxConcurrency(2) shouldBe TaskBudget(maxConcurrency = Some(2))

    val all = TaskBudget(Some(3), Some(5.seconds), Some(70L), Some(2))
    all.withMaxSteps(None) shouldBe TaskBudget(None, Some(5.seconds), Some(70L), Some(2))
    all.withTimeout(None) shouldBe TaskBudget(Some(3), None, Some(70L), Some(2))
    all.withMaxTokens(None) shouldBe TaskBudget(Some(3), Some(5.seconds), None, Some(2))
    all.withMaxConcurrency(None) shouldBe TaskBudget(Some(3), Some(5.seconds), Some(70L), None)
    all.withMaxSteps(None).withTimeout(None).withMaxTokens(None).withMaxConcurrency(None) shouldBe TaskBudget()
  }

  "toString" should "list the limits that are set, in field order, whatever order they were set in" in {
    TaskBudget().withMaxTokens(70L).withMaxSteps(3).toString shouldBe "TaskBudget(maxSteps=3, maxTokens=70)"
    TaskBudget().withMaxConcurrency(2).withTimeout(5.seconds).toString shouldBe
      "TaskBudget(timeout=5 seconds, maxConcurrency=2)"
    TaskBudget(Some(3), Some(5.seconds), Some(70L), Some(2)).toString shouldBe
      "TaskBudget(maxSteps=3, timeout=5 seconds, maxTokens=70, maxConcurrency=2)"
  }

  "validated" should "return the budget unchanged when every limit set is positive, or none is set" in {
    val positive = TaskBudget(Some(1), Some(1.millisecond), Some(1L), Some(1))
    positive.validated("r").value shouldBe positive
    TaskBudget().validated("r").value shouldBe TaskBudget()
  }

  it should "refuse each limit that is not positive, naming the limit and the subagent" in {
    val cases = Seq(
      TaskBudget().withMaxSteps(0)            -> "maxSteps must be positive, was 0",
      TaskBudget().withTimeout(Duration.Zero) -> "timeout must be positive, was 0 days",
      TaskBudget().withTimeout(-1.second)     -> "timeout must be positive, was -1 seconds",
      TaskBudget().withMaxTokens(0L)          -> "maxTokens must be positive, was 0",
      TaskBudget().withMaxConcurrency(0)      -> "maxConcurrency must be positive, was 0"
    )
    cases.foreach { case (budget, problem) =>
      val error = budget.validated("r").left.value
      withClue(budget.toString) {
        error shouldBe a[ValidationError]
        error.message should endWith(s"subagent 'r': $problem")
      }
    }
  }

  it should "name every limit that is not positive in one error" in {
    val message = TaskBudget(Some(0), Some(Duration.Zero), Some(0L), Some(-1)).validated("r").left.value.message
    Seq("maxSteps", "timeout", "maxTokens", "maxConcurrency").foreach(limit =>
      message should include(s"subagent 'r': $limit must be positive")
    )
  }
}
