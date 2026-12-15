package org.llm4s.agent.delegation

import org.llm4s.agent.AgentId
import org.llm4s.agent.graph.middleware.{ MiddlewareId, PermissionRule }
import org.llm4s.agent.graph.tool.Operation
import org.scalatest.OptionValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** [[DelegationPlan]]'s `toString`, one line per subagent for logs, and `find` (#3882). */
class DelegationPlanSpec extends AnyFlatSpec with Matchers with OptionValues {

  private val lead       = AgentId.unsafe("lead")
  private val researcher = AgentId.unsafe("researcher")
  private val reader     = AgentId.unsafe("reader")

  private def plan(
    parent: AgentId = lead,
    id: AgentId = researcher,
    ancestorRules: Vector[AncestorRules] = Vector.empty,
    modelInherited: Boolean = true,
    delegates: Boolean = false,
    depth: Int = 1,
    subagents: Vector[SubagentPlan] = Vector.empty
  ): SubagentPlan =
    SubagentPlan(
      parent = parent,
      id = id,
      toolName = s"task_${id.value}",
      tools = Vector(PlannedTool("own", granted = false), PlannedTool("shared", granted = true)),
      middleware = Vector(MiddlewareId("ancestor-permissions"), MiddlewareId("memory")),
      ancestorRules = ancestorRules,
      model = "ScriptedClient",
      modelInherited = modelInherited,
      budget = TaskBudget().withMaxSteps(4),
      delegates = delegates,
      depth = depth,
      maxDepth = 3,
      subagents = subagents
    )

  private val line =
    "  lead -> researcher via task_researcher: tools [own, shared (granted)]; middleware [ancestor-permissions, memory]" +
      "; model ScriptedClient (inherited); TaskBudget(maxSteps=4); does not delegate; depth 1 of 3"

  "An empty plan" should "say it has no subagents" in {
    DelegationPlan.empty.toString shouldBe "DelegationPlan(no subagents)"
    DelegationPlan(Vector.empty).toString shouldBe "DelegationPlan(no subagents)"
  }

  "A plan's toString" should "print a header, then one whole line per subagent" in {
    DelegationPlan(Vector(plan())).toString shouldBe s"DelegationPlan:\n$line"
  }

  it should "list ancestor rules only when there are some, and mark the model inherited only when it is" in {
    val rules = AncestorRules(
      lead,
      Vector(PermissionRule.allow(Operation.Invoke, "**"), PermissionRule.deny(Operation.Write, "/etc/**"))
    )
    val withRules = DelegationPlan(Vector(plan(ancestorRules = Vector(rules)))).toString
    withRules should include("middleware [ancestor-permissions, memory]; ancestor rules [lead: 2 rules]; model")
    (DelegationPlan(Vector(plan())).toString should not).include("ancestor rules")

    val own = DelegationPlan(Vector(plan(modelInherited = false))).toString
    own should include("; model ScriptedClient; TaskBudget(maxSteps=4)")
    (own should not).include("(inherited)")
  }

  it should "print a subagent that delegates, then its own subagents two spaces further in" in {
    val nested   = plan(parent = researcher, id = reader, depth = 2)
    val delegate = plan(delegates = true, subagents = Vector(nested))
    val lines    = DelegationPlan(Vector(delegate)).toString.linesIterator.toVector

    lines should have size 3
    lines(0) shouldBe "DelegationPlan:"
    lines(1) should (startWith("  lead -> researcher via ").and(endWith("; delegates; depth 1 of 3")))
    lines(2) should (startWith("    researcher -> reader via task_reader: ").and(
      endWith("; does not delegate; depth 2 of 3")
    ))
  }

  "find" should "return a top-level subagent of the parent named, and nothing under another parent" in {
    val nested = plan(parent = researcher, id = reader, depth = 2)
    val top    = plan(delegates = true, subagents = Vector(nested))
    val p      = DelegationPlan(Vector(top))

    p.find(lead, researcher).value shouldBe top
    p.find(reader, researcher) shouldBe None
    p.find(lead, reader) shouldBe None
    // a nested subagent is found in its parent's plan, not the family's
    p.find(researcher, reader) shouldBe None
    p.find(lead, researcher).value.subagents.find(_.id == reader).value shouldBe nested
  }
}
