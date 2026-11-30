package org.llm4s.effect.cats

import org.llm4s.testutil.TestTimeLimit

import java.util.concurrent.{ CountDownLatch, TimeUnit }

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import org.llm4s.agent.graph.{ GraphRuntime, InMemoryCheckpointer }
import org.llm4s.agent.testkit.Fixtures
import org.llm4s.error.{ CancelledError, SimpleError }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration.*

/** #3415: a one-shot `run(query)` whose turn fails or is cancelled forgets its thread, as `Agent.run` does. */
class AgentIOOneShotSpec extends AnyFlatSpec with TestTimeLimit with Matchers {
  import Fixtures.*

  private def incomplete(store: InMemoryCheckpointer): Int =
    store.incompleteThreads(None, None, 100).toOption.get.threads.size

  "AgentIO.run" should "forget the thread of a failed one-shot turn" in {
    val store = new InMemoryCheckpointer()
    val agent =
      agentOf(new Scripted(onComplete = () => Left(SimpleError("down"))))(_.withRuntime(new GraphRuntime(store)))
    AgentIO[IO](agent).run("q").attempt.unsafeRunSync().isLeft shouldBe true
    incomplete(store) shouldBe 0
    // the Scala one-shot run leaves none either
    agent.run("q").isLeft shouldBe true
    incomplete(store) shouldBe 0
  }

  it should "forget the thread of a cancelled one-shot turn once it has ended" in {
    val store   = new InMemoryCheckpointer()
    val started = new CountDownLatch(1)
    val client = new Scripted(onComplete = () => {
      started.countDown()
      parkUntilInterrupted()
      Left(CancelledError("test"))
    })
    val agent = agentOf(client)(_.withRuntime(new GraphRuntime(store)))
    val fiber = AgentIO[IO](agent).run("q").start.unsafeRunSync()
    started.await(DeadlineSeconds, TimeUnit.SECONDS) shouldBe true
    fiber.cancel.timeout(PromptSeconds.seconds).unsafeRunSync()
    incomplete(store) shouldBe 0
  }

  it should "run each evaluation of one run effect on a thread of its own" in {
    val task           = AgentIO[IO](agentOf(new Scripted())()).run("q")
    val (first, again) = task.flatMap(a => task.map(b => (a, b))).unsafeRunSync()
    first.threadId should not be again.threadId
    // the second evaluation did not inherit the first one's history
    again.messages.map(_.content) shouldBe first.messages.map(_.content)
  }

  it should "keep the thread of a turn that succeeded" in {
    val store  = new InMemoryCheckpointer()
    val agent  = agentOf(new Scripted())(_.withRuntime(new GraphRuntime(store)))
    val result = AgentIO[IO](agent).run("q").unsafeRunSync()
    agent.continueConversation(result, "again").isRight shouldBe true
  }
}
