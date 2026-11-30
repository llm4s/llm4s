package org.llm4s.pekko

import org.llm4s.agent.graph.{ GraphRuntime, InMemoryCheckpointer }
import org.llm4s.error.SimpleError
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.{ Await, ExecutionContext }
import scala.concurrent.duration.*
import scala.util.Try

/** #3415: a one-shot `run(query)` whose turn fails forgets its thread, as `Agent.run` does. */
class AgentPekkoOneShotSpec extends AnyFlatSpec with Matchers {
  import Fixtures.{ agentOf, Scripted }
  given ExecutionContext = ExecutionContext.global

  "AgentPekko.run" should "forget the thread of a failed one-shot turn" in {
    val store = new InMemoryCheckpointer()
    val agent =
      agentOf(new Scripted(onComplete = () => Left(SimpleError("down"))))(_.withRuntime(new GraphRuntime(store)))
    Try(Await.result(AgentPekko(agent).run("q"), 30.seconds)).isFailure shouldBe true
    store.incompleteThreads(None, None, 100).toOption.get.threads.size shouldBe 0
  }
}
