package org.llm4s.agent.agui

import org.llm4s.agent.Suspension
import org.llm4s.agent.delegation.{ ChildInterrupt, DelegatedAnswers, DelegatedRequest }
import org.llm4s.agent.graph.{ BreakpointPhase, InterruptId }
import org.llm4s.agent.graph.toolloop.{
  ApprovalRequest,
  BreakpointRequest,
  MiddlewareQuestionRequest,
  ToolQuestionRequest
}

/**
 * A [[Suspension]] as AG-UI interrupts (design, decision 4's table), in the order `ChildInterrupt.of` lists them:
 * approvals, tool questions, middleware questions, breakpoints, then delegated interrupts.
 */
private[agui] object AguiInterrupts:

  val ToolExecution: String = "ag-ui:tool-execution"

  object Reasons:
    val ToolCall: String           = "tool_call"
    val InputRequired: String      = "input_required"
    val MiddlewareQuestion: String = "llm4s:middleware_question"
    val Breakpoint: String         = "llm4s:breakpoint"
    val DelegatedApproval: String  = "llm4s:delegated_approval"

  def of(s: Suspension): Vector[AguiInterrupt] =
    s.approvals.map(approval) ++
      s.questions.map(question) ++
      s.middlewareQuestions.map(middlewareQuestion) ++
      s.breakpoints.map(breakpoint) ++
      s.delegated.map((id, d) => delegated(id, d, s))

  private def approval(id: InterruptId, r: ApprovalRequest): AguiInterrupt =
    AguiInterrupt(
      id.value,
      Reasons.ToolCall,
      message = Some(r.reason),
      toolCallId = Some(r.call.id.asString),
      responseSchema = Some(AguiInterrupt.approvalSchema),
      metadata = ujson.Obj(ToolExecution -> "server", "llm4s" -> ujson.Obj("tool" -> r.call.name))
    )

  private def question(id: InterruptId, r: ToolQuestionRequest): AguiInterrupt =
    AguiInterrupt(
      id.value,
      Reasons.InputRequired,
      toolCallId = Some(r.call.id.asString),
      responseSchema = answerSchema(r),
      metadata = ujson.Obj("llm4s" -> questionDetails(r))
    )

  private def middlewareQuestion(id: InterruptId, r: MiddlewareQuestionRequest): AguiInterrupt =
    AguiInterrupt(
      id.value,
      Reasons.MiddlewareQuestion,
      toolCallId = r.call.map(_.call.id.asString),
      metadata = ujson.Obj("llm4s" -> middlewareDetails(r))
    )

  private def breakpoint(id: InterruptId, r: BreakpointRequest): AguiInterrupt =
    AguiInterrupt(
      id.value,
      Reasons.Breakpoint,
      toolCallId = r.call.map(_.id.asString),
      metadata = ujson.Obj("llm4s" -> breakpointDetails(r))
    )

  /**
   * A delegated interrupt: never bound with `toolCallId` and never marked for server execution, since its call is in
   * the child's thread, which this stream does not carry; the child call's id, tool and (for an approval) arguments go
   * in `metadata.llm4s`, with the child's thread and agent and the root thread's `task` call (`taskCallId`).
   */
  private def delegated(id: InterruptId, d: DelegatedRequest, s: Suspension): AguiInterrupt =
    val root     = InterruptId(id.value.takeWhile(_ != DelegatedAnswers.Separator))
    val taskCall = s.taskCalls.get(root).map(_.asString)
    def where(details: ujson.Obj): ujson.Obj =
      details("threadId") = d.child.threadId.value
      details("agent") = d.child.agent.value
      taskCall.foreach(t => details("taskCallId") = t)
      details
    val base = AguiInterrupt(id.value, "", subagentRunId = Some(d.child.runId.value))
    d.request match
      case ChildInterrupt.Approval(_, r) =>
        base
          .withReason(Reasons.DelegatedApproval)
          .withMessage(r.reason)
          .withResponseSchema(AguiInterrupt.approvalSchema)
          .withMetadata(
            ujson.Obj(
              "llm4s" -> where(
                ujson.Obj(
                  "toolCallId" -> r.call.id.asString,
                  "tool"       -> r.call.name,
                  "arguments"  -> ujson.copy(r.call.arguments)
                )
              )
            )
          )
      case ChildInterrupt.Question(_, r) =>
        val details = questionDetails(r)
        details("toolCallId") = r.call.id.asString
        base
          .withReason(Reasons.InputRequired)
          .withResponseSchema(answerSchema(r))
          .withMetadata(ujson.Obj("llm4s" -> where(details)))
      case ChildInterrupt.MiddlewareQuestion(_, r) =>
        val details = middlewareDetails(r)
        r.call.foreach(c => details("toolCallId") = c.call.id.asString)
        base.withReason(Reasons.MiddlewareQuestion).withMetadata(ujson.Obj("llm4s" -> where(details)))
      case ChildInterrupt.Breakpoint(_, r) =>
        val details = breakpointDetails(r)
        r.call.foreach(c => details("toolCallId") = c.id.asString)
        base.withReason(Reasons.Breakpoint).withMetadata(ujson.Obj("llm4s" -> where(details)))
      // `flatten` never lists a nested one (its leaf names the grandchild); kept total by mapping the leaf it holds
      case ChildInterrupt.Delegated(_, nested) => delegated(id, nested, s)

  /** The schema the asking tool declared for its answer, if any (RFC 0016); a copy, as `ujson` values are mutable. */
  private def answerSchema(r: ToolQuestionRequest): Option[ujson.Obj] =
    r.answerSchema.map(schema => ujson.copy(schema).obj)

  private def questionDetails(r: ToolQuestionRequest): ujson.Obj =
    ujson.Obj("tool" -> r.call.name, "question" -> ujson.copy(r.question))

  private def middlewareDetails(r: MiddlewareQuestionRequest): ujson.Obj =
    ujson.Obj("middleware" -> r.middleware.value, "question" -> ujson.copy(r.question))

  private def breakpointDetails(r: BreakpointRequest): ujson.Obj =
    val phase = r.phase match
      case BreakpointPhase.Before => "before"
      case BreakpointPhase.After  => "after"
    ujson.Obj("node" -> r.node.value, "phase" -> phase)
