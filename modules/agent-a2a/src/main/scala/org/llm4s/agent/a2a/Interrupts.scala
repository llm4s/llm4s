package org.llm4s.agent.a2a

import org.llm4s.agent.Suspension
import org.llm4s.agent.delegation.ChildInterrupt
import org.llm4s.agent.graph.{ Breakpoint, InterruptId }
import org.llm4s.agent.graph.toolloop.{ ApprovalDecision, ApprovalRequest, BreakpointRequest, ToolQuestionRequest }

/** What kind of answer a pending interrupt takes. */
private[a2a] enum InterruptKind(val wire: String):
  case Approval   extends InterruptKind("approval")
  case Question   extends InterruptKind("question")
  case Breakpoint extends InterruptKind("breakpoint")
  case Delegated  extends InterruptKind("delegated")

/**
 * One interrupt a suspended task waits on, and how the input-required status describes it. `answerAs` is the kind
 * whose answer it takes: its own, or for a subagent's interrupt the kind of the interrupt the subagent waits on.
 */
final private[a2a] case class PendingInterrupt(
  id: InterruptId,
  kind: InterruptKind,
  description: ujson.Obj,
  answerAs: InterruptKind
)

/**
 * A `Suspension` as A2A input: the interrupts an input-required status lists in its data part, and the answers a
 * client's next message on the task gives them.
 */
private[a2a] object Interrupts:

  val AnswersField = "answers"

  private type Fields = Seq[(String, ujson.Value)]

  private def approval(r: ApprovalRequest): Fields =
    Seq(
      "toolCallId" -> r.call.id.asString,
      "tool"       -> r.call.name,
      "arguments"  -> r.call.arguments,
      "reason"     -> r.reason
    )

  /** A tool's question, with the schema of its answer when the tool declared one (RFC 0016). */
  private def toolQuestion(r: ToolQuestionRequest): Fields =
    Seq[(String, ujson.Value)]("toolCallId" -> r.call.id.asString, "tool" -> r.call.name, "question" -> r.question) ++
      r.answerSchema.map(schema => "answerSchema" -> ujson.copy(schema))

  private def breakpoint(r: BreakpointRequest): Fields =
    Seq[(String, ujson.Value)]("node" -> r.node.value, "phase" -> r.phase.toString) ++
      r.call.toSeq.flatMap(c => Seq[(String, ujson.Value)]("toolCallId" -> c.id.asString, "tool" -> c.name))

  /** What a subagent's interrupt waits on: its kind, and the fields that kind is described by. */
  private def child(interrupt: ChildInterrupt): (InterruptKind, Fields) = interrupt match
    case ChildInterrupt.Approval(_, r)           => InterruptKind.Approval   -> approval(r)
    case ChildInterrupt.Question(_, r)           => InterruptKind.Question   -> toolQuestion(r)
    case ChildInterrupt.MiddlewareQuestion(_, r) => InterruptKind.Question   -> Seq("question" -> r.question)
    case ChildInterrupt.Breakpoint(_, r)         => InterruptKind.Breakpoint -> breakpoint(r)
    case ChildInterrupt.Delegated(_, r)          => child(r.request)

  /** Every interrupt of `suspension`, in the order the agent lists them. */
  def pending(suspension: Suspension): Vector[PendingInterrupt] =
    def entry(id: InterruptId, kind: InterruptKind, fields: Fields, answerAs: Option[InterruptKind] = None) =
      PendingInterrupt(
        id,
        kind,
        ujson.Obj.from(Seq("id" -> ujson.Str(id.value), "kind" -> ujson.Str(kind.wire)) ++ fields),
        answerAs.getOrElse(kind)
      )
    suspension.approvals.map((id, r) => entry(id, InterruptKind.Approval, approval(r))) ++
      suspension.questions.map((id, r) => entry(id, InterruptKind.Question, toolQuestion(r))) ++
      suspension.middlewareQuestions.map((id, r) => entry(id, InterruptKind.Question, Seq("question" -> r.question))) ++
      suspension.breakpoints.map((id, r) => entry(id, InterruptKind.Breakpoint, breakpoint(r))) ++
      suspension.delegated.map { (id, r) =>
        // only what a client needs to answer: the subagent's name and its interrupt, never the child run's ids
        val (kind, fields) = child(r.request)
        val request        = ujson.Obj.from(Seq("kind" -> ujson.Str(kind.wire)) ++ fields)
        entry(id, InterruptKind.Delegated, Seq("agent" -> r.child.agent.value, "request" -> request), Some(kind))
      }

  /**
   * What an interrupt asks, for a client that shows text only: a question that is a text or has a text `prompt`.
   * A subagent's interrupt asks what its `request` asks. `None` for any other question, an approval or a breakpoint.
   */
  private def questionText(description: ujson.Obj): Option[String] =
    val asked = description.value.get("question") match
      case Some(ujson.Str(text)) => Some(text)
      case Some(q: ujson.Obj)    => q.value.get("prompt").flatMap(_.strOpt)
      case _ => description.value.get("request").flatMap(_.objOpt).flatMap(r => questionText(ujson.Obj(r)))
    asked.map(_.trim).filter(_.nonEmpty)

  /** The status message's parts for a task waiting on `pending`: text with the questions, and the interrupts as data. */
  def parts(pending: Vector[PendingInterrupt]): Vector[ujson.Obj] =
    val noun      = if pending.size == 1 then "interrupt" else "interrupts"
    val summary   = s"The agent needs input: answer ${pending.size} pending $noun."
    val questions = pending.flatMap(p => questionText(p.description))
    Vector(
      Wire.text((summary +: questions).mkString("\n")),
      Wire.data(ujson.Obj("interrupts" -> ujson.Arr.from(pending.map(_.description))))
    )

  /**
   * The answers in a message's `parts` to some of `pending`, as `Agent.resume` takes them. A data part
   * `{"answers": {"<interrupt id>": <answer>}}` answers by id; with no such part, a message whose only pending
   * interrupt is a question answers it with its text. An approval's answer is `{"decision": "approve"}`,
   * `{"decision": "reject", "reason": "..."}` or `{"decision": "edit", "arguments": {...}}`; a question's is its
   * value; a breakpoint's value is ignored, because an agent's breakpoint only proceeds; a delegated interrupt's is the
   * answer its `request.kind` takes.
   */
  def answers(
    pending: Vector[PendingInterrupt],
    parts: Vector[ujson.Value]
  ): Either[RpcError, Map[InterruptId, ujson.Value]] =
    val byId = pending.map(p => p.id.value -> p).toMap
    val supplied = parts.collectFirst {
      case part if part.objOpt.flatMap(_.get("data")).flatMap(_.objOpt).exists(_.contains(AnswersField)) =>
        part("data")(AnswersField)
    }
    supplied match
      case Some(answers) =>
        answers.objOpt match
          case None => Left(RpcError.invalidParams(s"'$AnswersField' must be an object of interrupt id to answer"))
          case Some(obj) if obj.isEmpty => Left(RpcError.invalidParams(s"'$AnswersField' answers no interrupt"))
          case Some(obj) =>
            obj.toVector
              .map { (id, value) =>
                byId.get(id) match
                  case None    => Left(RpcError.invalidParams(s"interrupt '$id' is not pending on this task"))
                  case Some(p) => answer(p, value).map(p.id -> _)
              }
              .foldLeft[Either[RpcError, Map[InterruptId, ujson.Value]]](Right(Map.empty)) { (acc, next) =>
                acc.flatMap(m => next.map(m + _))
              }
      case None =>
        val text = parts.flatMap(_.objOpt.flatMap(_.get("text")).flatMap(_.strOpt)).mkString("\n")
        pending match
          case Vector(p) if p.answerAs == InterruptKind.Question && text.trim.nonEmpty =>
            Right(Map(p.id -> ujson.Str(text)))
          case _ =>
            Left(
              RpcError.invalidParams(
                s"the task is waiting on ${pending.size} interrupt(s): answer them with a data part " +
                  s"""{"$AnswersField": {"<interrupt id>": <answer>}}"""
              )
            )

  private def answer(p: PendingInterrupt, value: ujson.Value): Either[RpcError, ujson.Value] = p.answerAs match
    case InterruptKind.Approval                           => decision(p.id, value).map(upickle.default.writeJs(_))
    case InterruptKind.Breakpoint                         => Right(Breakpoint.proceed)
    case InterruptKind.Question | InterruptKind.Delegated => Right(value)

  private def decision(id: InterruptId, value: ujson.Value): Either[RpcError, ApprovalDecision] =
    val obj = value.objOpt.getOrElse(ujson.Obj().value)
    def bad = RpcError.invalidParams(
      s"""the answer to approval '${id.value}' must be {"decision": "approve"}, """ +
        """{"decision": "reject", "reason": "..."} or {"decision": "edit", "arguments": {...}}"""
    )
    obj.get("decision").flatMap(_.strOpt) match
      case Some("approve") => Right(ApprovalDecision.Approve)
      case Some("reject") =>
        val reason = obj.get("reason").flatMap(_.strOpt).filter(_.trim.nonEmpty).getOrElse("rejected by the client")
        Right(ApprovalDecision.Reject(reason))
      case Some("edit") =>
        obj.get("arguments").filter(_.objOpt.isDefined) match
          case Some(arguments) => Right(ApprovalDecision.Edit(arguments))
          case None            => Left(bad)
      case _ => Left(bad)
