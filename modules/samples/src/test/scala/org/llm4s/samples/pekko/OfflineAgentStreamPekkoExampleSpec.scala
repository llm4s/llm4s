package org.llm4s.samples.pekko

import org.apache.pekko.actor.ActorSystem
import org.llm4s.samples.pekko.OfflineAgentStreamPekkoExample.*
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.Await
import scala.concurrent.duration.*

/** [[OfflineAgentStreamPekkoExample]]: the scripted answer arrives as several streamed deltas, then as the answer. */
class OfflineAgentStreamPekkoExampleSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll {

  private given system: ActorSystem = ActorSystem("offline-agent-stream-pekko-spec")

  override def afterAll(): Unit = {
    Await.result(system.terminate(), 30.seconds)
    super.afterAll()
  }

  "OfflineAgentStreamPekkoExample" should "stream the scripted answer as deltas, then answer with it" in {
    val client           = scripted
    val (deltas, answer) = Await.result(streamTurn(client), 1.minute)
    deltas.size should be > 1
    deltas.mkString shouldBe Answer
    answer shouldBe Answer
    client.calls.size shouldBe 1
    client.calls.head.streamed shouldBe true
  }

  it should "hand each delta to the callback as it arrives, in order" in {
    val seen        = Vector.newBuilder[String]
    val (deltas, _) = Await.result(streamTurn(scripted, delta => seen.addOne(delta): Unit), 1.minute)
    deltas should not be empty
    seen.result() shouldBe deltas
  }
}
