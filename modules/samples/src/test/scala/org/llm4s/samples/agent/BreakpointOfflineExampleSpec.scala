package org.llm4s.samples.agent

import org.llm4s.agent.graph.{ BreakpointPhase, NodeId }
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

class BreakpointOfflineExampleSpec extends AnyFunSuite with Matchers {
  private lazy val result = BreakpointOfflineExample.run().fold(error => fail(error.formatted), identity)

  /** The node `AgentNode.Tool` names on the sample's agent, `assistant`. */
  private val ToolNode = NodeId("assistant/call-tool")

  private val ScriptedAnswer = """The lookup returned: {"orderId":"A-17","status":"shipped"}"""

  test("withInterruptBefore stops the run on exactly one breakpoint, before the tool call runs") {
    val held = result.before.held
    held should have size 1
    held.head.node shouldBe ToolNode
    held.head.phase shouldBe BreakpointPhase.Before
    held.head.call.map(_.name) shouldBe Some("lookup_order")
  }

  test("agent.pending reports the breakpoint the run stopped on") {
    result.before.pending shouldBe result.before.held
    result.after.pending shouldBe result.after.held
  }

  test("before the tool: the tool has not run at the stop, and runs once after proceed") {
    result.before.lookupsAtStop shouldBe 0
    result.before.lookupsAtEnd shouldBe 1
  }

  test("the run continues to the scripted answer, which quotes the tool result") {
    result.before.finalAnswer shouldBe ScriptedAnswer
    result.after.finalAnswer shouldBe ScriptedAnswer
  }

  test("withInterruptAfter stops the run after the tool ran, and proceed does not run it again") {
    val held = result.after.held
    held should have size 1
    held.head.node shouldBe ToolNode
    held.head.phase shouldBe BreakpointPhase.After
    result.after.lookupsAtStop shouldBe 1
    result.after.lookupsAtEnd shouldBe 1
  }
}
