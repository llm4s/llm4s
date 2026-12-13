package org.llm4s.samples.agent

import org.llm4s.agent.graph.CheckpointStatus
import org.llm4s.agent.service.EntryOutcome
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

class OfflineRunQueueExampleSpec extends AnyFunSuite with Matchers {
  private val result = OfflineRunQueueExample.run().fold(error => fail(error.formatted), identity)

  test("both questions are queued, each on its own thread") {
    result.questions should have size 2
    result.questions.map(_.ticket.threadId).distinct should have size 2
  }

  test("each entry closes Done with its thread Completed") {
    result.questions.foreach { asked =>
      withClue(s"${asked.question}: ") {
        asked.entry.outcome match {
          case Some(EntryOutcome.Done(_, status)) => status shouldBe Some(CheckpointStatus.Completed)
          case other                              => fail(s"expected the entry to close Done, got $other")
        }
      }
    }
  }

  test("each entry is run in exactly one attempt") {
    result.questions.foreach(asked => asked.entry.attempts should have size 1)
  }

  test("the model is asked each question once") {
    result.modelAsked should contain theSameElementsAs result.questions.map(_.question)
  }

  test("each outcome names its thread's latest checkpoint, written by the entry's attempt") {
    result.questions.foreach { asked =>
      val latest = asked.latest.getOrElse(fail(s"no checkpoint for ${asked.ticket.threadId.value}"))
      asked.entry.outcome match {
        case Some(EntryOutcome.Done(checkpointId, _)) => checkpointId shouldBe Some(latest.id)
        case other                                    => fail(s"expected the entry to close Done, got $other")
      }
      latest.runId shouldBe asked.entry.attempts.head.runId.value
    }
  }
}
