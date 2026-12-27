package org.llm4s.agent.agui

import org.llm4s.agent.Suspension
import org.llm4s.agent.delegation.{ ChildInterrupt, DelegatedRequest }
import org.llm4s.agent.graph.{ Breakpoint, InterruptId }
import org.llm4s.agent.graph.toolloop.ApprovalDecision
import org.llm4s.llmconnect.model.{ ToolCall, ToolCallId }

/**
 * A `resume` checked against the thread's pending [[Suspension]] and turned into `Agent.resume`'s answers (design,
 * decision 4). AG-UI forbids a partial resume, which llm4s accepts, so every pending interrupt must be answered and
 * no other, before anything runs.
 */
private[agui] object AguiResumes:

  /** Why a resume is refused: the `RUN_ERROR` code and message. */
  final case class Refusal(code: String, message: String)

  /** The answer to a rejection whose payload gave no reason. */
  val RejectedByUser: String = "rejected by the user"

  /** The answer to a `cancelled` approval. */
  val CancelledByUser: String = "cancelled by the user"

  private enum Kind:
    case Approval, Answer, Hold

  /**
   * The tool calls a run resuming `s` answers (design, decision 2): each interrupt's own call, and for a delegated
   * one the root thread's `task` call it goes through. Their `TOOL_CALL_START` was the suspending run's.
   */
  def answering(s: Suspension): Set[ToolCallId] = held(s).map(_.id).toSet ++ s.taskCalls.values

  /**
   * The calls of `s` the client's own tools take (RFC 0017), those that wait on it and those the server still holds. A
   * resuming run never streams one: it is sent when it waits on the client, and its result is the client's own, or an
   * error the closing snapshot shows.
   */
  def clientOwned(s: Suspension, isClient: String => Boolean): Set[ToolCallId] =
    s.clientCalls.map(_._2.call.id).toSet ++ held(s).filter(c => isClient(c.name)).map(_.id)

  /** The id of the stored message that made the calls of `s`: they are all of one. */
  def message(s: Suspension): Option[String] =
    s.clientCalls
      .map(_._2.assistantMessageId)
      .headOption
      .orElse(s.approvals.map(_._2.assistantMessageId).headOption)
      .orElse(s.questions.map(_._2.assistantMessageId).headOption)
      .orElse(s.middlewareQuestions.flatMap(_._2.call.map(_.assistantMessageId)).headOption)

  /** The calls the interrupts of `s` hold. */
  private def held(s: Suspension): Vector[ToolCall] =
    s.approvals.map(_._2.call) ++
      s.questions.map(_._2.call) ++
      s.middlewareQuestions.flatMap(_._2.call.map(_.call)) ++
      s.breakpoints.flatMap(_._2.call)

  /** `resume` as answers to `s`, or why it is refused; ids not pending are named before unanswered ones. */
  def answers(s: Suspension, resume: Vector[AguiResume]): Either[Refusal, Map[InterruptId, ujson.Value]] =
    val kinds: Map[String, Kind] =
      (s.approvals.map(_._1.value -> Kind.Approval) ++
        s.questions.map(_._1.value -> Kind.Answer) ++
        s.middlewareQuestions.map(_._1.value -> Kind.Answer) ++
        s.breakpoints.map(_._1.value -> Kind.Hold) ++
        s.delegated.map((id, d) => id.value -> delegated(d))).toMap
    val sent    = resume.map(_.interruptId)
    val unknown = sent.filterNot(kinds.contains)
    val missing = kinds.keys.filterNot(sent.toSet).toVector.sorted
    if unknown.nonEmpty then
      Left(Refusal(AguiMapper.Codes.InterruptNotPending, s"not pending: ${unknown.mkString(", ")}"))
    else if missing.nonEmpty then
      Left(
        Refusal(
          AguiMapper.Codes.ResumeIncomplete,
          s"every pending interrupt must be answered; not: ${missing.mkString(", ")}"
        )
      )
    else
      resume.foldLeft[Either[Refusal, Map[InterruptId, ujson.Value]]](Right(Map.empty)) { (acc, entry) =>
        acc.flatMap(done =>
          answer(kinds(entry.interruptId), entry).map(v => done + (InterruptId(entry.interruptId) -> v))
        )
      }

  private def delegated(d: DelegatedRequest): Kind = d.request match
    case ChildInterrupt.Approval(_, _)           => Kind.Approval
    case ChildInterrupt.Question(_, _)           => Kind.Answer
    case ChildInterrupt.MiddlewareQuestion(_, _) => Kind.Answer
    case ChildInterrupt.Breakpoint(_, _)         => Kind.Hold
    case ChildInterrupt.Delegated(_, nested)     => delegated(nested)

  private def answer(kind: Kind, entry: AguiResume): Either[Refusal, ujson.Value] =
    (kind, entry) match
      case (Kind.Approval, AguiResume.Cancelled(_)) => Right(write(ApprovalDecision.Reject(CancelledByUser)))
      case (Kind.Approval, AguiResume.Resolved(id, payload)) =>
        decision(payload)
          .map(write)
          .toRight(
            Refusal(
              AguiMapper.Codes.InvalidPayload,
              s"the answer to approval $id must be {approved: boolean, editedArgs?: object, reason?: string}"
            )
          )
      case (Kind.Answer, AguiResume.Resolved(_, payload)) => Right(payload.getOrElse(ujson.Null))
      case (Kind.Hold, AguiResume.Resolved(_, _))         => Right(Breakpoint.proceed)
      case (_, AguiResume.Cancelled(id)) =>
        Left(
          Refusal(
            AguiMapper.Codes.CancelUnsupported,
            s"interrupt $id cannot be cancelled: only an approval can; answer it instead"
          )
        )

  /** AG-UI's recommended approval answer as an llm4s decision; `None` for any other payload. */
  private def decision(payload: Option[ujson.Value]): Option[ApprovalDecision] = payload match
    case Some(o: ujson.Obj) =>
      val edited = o.value.get("editedArgs").filter(_ != ujson.Null)
      val reason = o.value.get("reason").filter(_ != ujson.Null)
      (o.value.get("approved"), edited, reason) match
        case (Some(ujson.Bool(true)), None, _)                  => Some(ApprovalDecision.Approve)
        case (Some(ujson.Bool(true)), Some(args: ujson.Obj), _) => Some(ApprovalDecision.Edit(args))
        case (Some(ujson.Bool(false)), _, None)                 => Some(ApprovalDecision.Reject(RejectedByUser))
        case (Some(ujson.Bool(false)), _, Some(ujson.Str(r))) =>
          Some(ApprovalDecision.Reject(if r.trim.isEmpty then RejectedByUser else r))
        case _ => None
    case _ => None

  private def write(decision: ApprovalDecision): ujson.Value = upickle.default.writeJs(decision)
