package org.llm4s.zio

import java.util.concurrent.{ CountDownLatch, TimeUnit }

import org.llm4s.agent.graph.{ GraphRuntime, InMemoryCheckpointer }
import org.llm4s.agent.testkit.Fixtures
import org.llm4s.error.{ CancelledError, SimpleError }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.{ Runtime, Unsafe, ZIO }

/** #3415: a one-shot `run(query)` whose turn fails or is interrupted forgets its thread, as `Agent.run` does. */
class AgentZOneShotSpec extends AnyFlatSpec with Matchers {
  import Fixtures.*

  private def unsafeRun[E, A](zio: ZIO[Any, E, A]): A =
    Unsafe.unsafe(implicit u => Runtime.default.unsafe.run(zio).getOrThrowFiberFailure())

  private def incomplete(store: InMemoryCheckpointer): Int =
    store.incompleteThreads(None, None, 100).toOption.get.threads.size

  "AgentZ.run" should "forget the thread of a failed one-shot turn" in {
    val store = new InMemoryCheckpointer()
    val agent =
      agentOf(new Scripted(onComplete = () => Left(SimpleError("down"))))(_.withRuntime(new GraphRuntime(store)))
    unsafeRun(AgentZ(agent).run("q").either).isLeft shouldBe true
    incomplete(store) shouldBe 0
  }

  it should "run each evaluation of one run effect on a thread of its own" in {
    val task           = AgentZ(agentOf(new Scripted())()).run("q")
    val (first, again) = unsafeRun(task.zip(task))
    first.threadId should not be again.threadId
    // the second evaluation did not inherit the first one's history
    again.messages.map(_.content) shouldBe first.messages.map(_.content)
  }

  it should "forget the thread of an interrupted one-shot turn once it has ended" in {
    val store   = new InMemoryCheckpointer()
    val started = new CountDownLatch(1)
    val client = new Scripted(onComplete = () => {
      started.countDown()
      parkUntilInterrupted()
      Left(CancelledError("test"))
    })
    val agent = agentOf(client)(_.withRuntime(new GraphRuntime(store)))
    unsafeRun(for {
      fiber <- AgentZ(agent).run("q").fork
      _     <- ZIO.attemptBlocking(started.await(DeadlineSeconds, TimeUnit.SECONDS)).orDie
      _     <- fiber.interrupt
    } yield ())
    incomplete(store) shouldBe 0
  }
}
