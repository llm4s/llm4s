package org.llm4s.samples.agent

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

class TodoPlanOfflineExampleSpec extends AnyFunSuite with Matchers {
  private lazy val result = TodoPlanOfflineExample.run().fold(error => fail(error.formatted), identity)

  test("the model sees no plan before it writes one, and the plan on its next turn") {
    result.firstCallPlan shouldBe None
    result.secondTurnPlan should include("Outline the report")
    result.secondTurnPlan should include("Write the summary")
  }

  test("both turns end with the scripted answers") {
    result.answers shouldBe Vector(
      "Plan written; starting on the outline.",
      "The outline is done; the summary is next."
    )
  }

  test("a list longer than maxTodos comes back to the model as a tool error") {
    result.limitError should include("write_todos")
    result.limitError should include("2 items is above maxItems 1")
  }
}
