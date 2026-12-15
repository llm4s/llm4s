package org.llm4s.agent.graph

import org.llm4s.agent.graph.GraphTestSupport.*
import org.llm4s.error.CancelledError
import org.llm4s.testutil.TestTimeLimit
import org.llm4s.types.Result
import org.scalatest.{ EitherValues, OptionValues }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.{ CountDownLatch, LinkedBlockingQueue, TimeUnit }
import scala.concurrent.duration.*

/**
 * A claim ttl over half of `FiniteDuration`'s range (about 146 years) is valid, but twice it is past the longest
 * `FiniteDuration`; the runtime's bounds of twice the ttl must not overflow (#4030).
 */
class ClaimTtlOverflowSpec extends AnyFlatSpec with TestTimeLimit with Matchers with EitherValues with OptionValues {

  private val thread  = ThreadId("t")
  private val longTtl = (200 * 365).days
  private val log     = StateKey.appending[String]("log")

  private val oneStep: CompiledGraph[String, Vector[String]] = {
    val b    = GraphBuilder("one", "v1")
    val step = b.node[String]("step", writes = Set(log))((input, _, _) => continue(Command.empty.update(log, input)))
    b.compile(step)(_.get(log)).value
  }

  "A run whose claim ttl is over half of FiniteDuration's range" should "run to the end, in every durability mode" in {
    for durability <- Durability.values do
      withClue(s"$durability: ") {
        val runtime = GraphRuntime(InMemoryCheckpointer(), claims = ClaimPolicy(ttl = longTtl, renewEvery = 1.hour))
        await(runtime.start(thread, oneStep, "x", RunConfig(), durability).value).completed._2 shouldBe Vector("x")
      }
  }

  it should "wait for its run thread once its claim is lost, rather than give it up at once" in {
    val entered     = new CountDownLatch(1)
    val interrupted = new CountDownLatch(1)
    val gate        = new CountDownLatch(1)
    // a node that ignores its interrupt until the gate opens
    val stubborn: CompiledGraph[String, Vector[String]] = {
      val b = GraphBuilder("stubborn", "v1")
      val step = b.node[String]("step", writes = Set(log)) { (input, _, _) =>
        entered.countDown()
        while CancelledError.catchInterrupt(gate.await(30, TimeUnit.SECONDS)).isLeft do interrupted.countDown()
        continue(Command.empty.update(log, input))
      }
      b.compile(step)(_.get(log)).value
    }
    @volatile var refusing = false
    val store = new ForwardingCheckpointer(InMemoryCheckpointer()) {
      override def renew(threadId: ThreadId, token: FencingToken, ttl: FiniteDuration) =
        if refusing then Left(GraphError.StaleClaim(threadId.value, token, Some(FencingToken(token.value + 1))))
        else super.renew(threadId, token, ttl)
    }
    val runtime = GraphRuntime(store, claims = ClaimPolicy(ttl = longTtl, renewEvery = 10.millis))
    val handle  = runtime.start(thread, stubborn, "x", RunConfig()).value
    entered.await(5, TimeUnit.SECONDS) shouldBe true
    refusing = true
    interrupted.await(5, TimeUnit.SECONDS) shouldBe true // the loss was found and the run stopped

    val ended = new LinkedBlockingQueue[Result[RunResult[Vector[String]]]]()
    Thread.ofVirtual().start(() => ended.offer(handle.await()): Unit)
    // the loss bound is twice the ttl: the run has not been given up on without its run thread
    Option(ended.poll(500, TimeUnit.MILLISECONDS)) shouldBe None
    gate.countDown()
    Option(ended.poll(5, TimeUnit.SECONDS)).value.value.failed._2 shouldBe a[GraphError.ClaimLost]
  }
}
