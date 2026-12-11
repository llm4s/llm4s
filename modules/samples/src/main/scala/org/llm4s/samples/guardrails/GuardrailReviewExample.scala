package org.llm4s.samples.guardrails

import org.llm4s.agent.Agent
import org.llm4s.agent.AgentStatus
import org.llm4s.agent.graph.middleware.GuardrailReview
import org.llm4s.agent.graph.middleware.GuardrailReviewMiddleware
import org.llm4s.agent.graph.middleware.GuardrailVerdict
import org.llm4s.agent.graph.toolloop.ToolLoop
import org.llm4s.agent.guardrails.builtin.LengthCheck
import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.model.AssistantMessage
import org.llm4s.llmconnect.model.Conversation
import org.llm4s.llmconnect.model.UserMessage
import org.llm4s.samples.cookbook.ScriptedClient
import org.llm4s.types.Result

/**
 * Lets a reviewer decide what happens to a query a guardrail refuses, with a scripted model.
 *
 * `GuardrailReviewMiddleware` runs its guardrails the way `GuardrailMiddleware` does, but a
 * refusal suspends the turn with a `GuardrailReview` instead of blocking it, and the reviewer's
 * `GuardrailVerdict` decides: `Allow` lets the text through, `Edit` replaces it, `Block` blocks the
 * run as `GuardrailMiddleware` would have.
 *
 * Three runs ask the same over-long query (refused by `LengthCheck(1, 40)`), answered `Allow`,
 * `Edit("shorter question")` and `Block`, plus one short query that passes untouched, so no
 * question is asked for it.
 *
 * Run with no API key or network access:
 * `sbt "samples/runMain org.llm4s.samples.guardrails.GuardrailReviewExample"`
 */
object GuardrailReviewExample {

  /**
   * What one run did, for `main` to print and for the spec to check.
   *
   * @param query     the query the run started with
   * @param decision  the reviewer's verdict, or `"no review"` when nothing was asked
   * @param reviewed  whether the run suspended with a `GuardrailReview`
   * @param phase     the suspended phase (`Input` here; `""` when nothing was asked)
   * @param guardrail the refusing guardrail's name (`""` when nothing was asked)
   * @param reason    why it refused (`""` when nothing was asked)
   * @param modelSaw  the last user text the model was called with (`""` when it was never called)
   * @param outcome   the run's answer, or how it was blocked
   * @param calls     how many times the model was called
   */
  final case class ReviewRun(
    query: String,
    decision: String,
    reviewed: Boolean,
    phase: String,
    guardrail: String,
    reason: String,
    modelSaw: String,
    outcome: String,
    calls: Int
  )

  val RefusedQuery: String = "Please write a very long bedtime story about dragons, castles and knights."
  val EditedQuery: String  = "shorter question"
  val PassingQuery: String = "Hi"

  private def lastUserText(conversation: Conversation): String =
    conversation.messages.collect { case message: UserMessage => message.content }.lastOption.getOrElse("")

  private def echoClient: ScriptedClient =
    new ScriptedClient((conversation, _) => Right(AssistantMessage(s"Echo: ${lastUserText(conversation)}")))

  private def reviewOnce(query: String, verdict: GuardrailVerdict, decision: String): Result[ReviewRun] = {
    val client = echoClient
    for {
      agent <- Agent
        .builder("guardrail-review-example", client)
        .withMiddleware(new GuardrailReviewMiddleware(input = Seq(LengthCheck(1, 40)), output = Seq.empty))
        .build()
      parked <- agent.run(query)
      suspension <- parked.status match {
        case AgentStatus.Suspended(s) if s.middlewareQuestions.sizeIs == 1 => Right(s)
        case other =>
          Left(ValidationError("guardrail review example", s"expected one middleware question, got $other"))
      }
      idAndRequest = suspension.middlewareQuestions.head
      review <- ToolLoop
        .middlewareQuestion[GuardrailReview](idAndRequest._2)
        .left
        .map(error => ValidationError("guardrail review example", error.message))
      completed <- agent.resume(parked.threadId, Map(parked.reply[GuardrailVerdict](idAndRequest._1, verdict)))
      outcome <- completed.status match {
        case AgentStatus.Blocked(guardrail, _) => Right(s"blocked by $guardrail")
        case _ =>
          completed.answer.toRight(
            ValidationError("guardrail review example", s"expected an answer, got ${completed.status}")
          )
      }
      seen = client.calls.lastOption.map { case (conversation, _) => lastUserText(conversation) }.getOrElse("")
    } yield ReviewRun(
      query,
      decision,
      reviewed = true,
      review.phase.toString,
      review.guardrail,
      review.reason,
      seen,
      outcome,
      client.calls.size
    )
  }

  private def passThrough(query: String): Result[ReviewRun] = {
    val client = echoClient
    for {
      agent <- Agent
        .builder("guardrail-review-example", client)
        .withMiddleware(new GuardrailReviewMiddleware(input = Seq(LengthCheck(1, 40)), output = Seq.empty))
        .build()
      completed <- agent.run(query)
      _ <- completed.status match {
        case AgentStatus.Suspended(_) =>
          Left(ValidationError("guardrail review example", s"expected no question for $query"))
        case _ => Right(())
      }
      answer <- completed.answer.toRight(
        ValidationError("guardrail review example", s"expected an answer, got ${completed.status}")
      )
      seen = client.calls.lastOption.map { case (conversation, _) => lastUserText(conversation) }.getOrElse("")
    } yield ReviewRun(query, "no review", reviewed = false, "", "", "", seen, answer, client.calls.size)
  }

  def run(): Result[Vector[ReviewRun]] =
    for {
      allowed <- reviewOnce(RefusedQuery, GuardrailVerdict.Allow, "allow")
      edited  <- reviewOnce(RefusedQuery, GuardrailVerdict.Edit(EditedQuery), s"edit to $EditedQuery")
      blocked <- reviewOnce(RefusedQuery, GuardrailVerdict.Block, "block")
      passing <- passThrough(PassingQuery)
    } yield Vector(allowed, edited, blocked, passing)

  def main(args: Array[String]): Unit =
    run() match {
      case Right(runs) =>
        runs.foreach { r =>
          println(s"query:    ${r.query}")
          println(s"decision: ${r.decision}")
          println(s"reviewed: ${r.reviewed}")
          println(s"phase/guardrail/reason: ${r.phase} / ${r.guardrail} / ${r.reason}")
          println(s"model saw:  ${r.modelSaw}")
          println(s"calls:      ${r.calls}")
          println(s"outcome:    ${r.outcome}")
        }
      case Left(error) =>
        println(s"Guardrail review example failed: ${error.formatted}")
        sys.exit(1)
    }
}
