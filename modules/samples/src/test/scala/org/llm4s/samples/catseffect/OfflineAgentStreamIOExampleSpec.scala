package org.llm4s.samples.catseffect

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import org.llm4s.samples.catseffect.OfflineAgentStreamIOExample.*
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** [[OfflineAgentStreamIOExample]]: the scripted answer arrives as several streamed deltas, then as the answer. */
class OfflineAgentStreamIOExampleSpec extends AnyFlatSpec with Matchers {

  "OfflineAgentStreamIOExample" should "stream the scripted answer as deltas, then answer with it" in {
    val client           = scripted
    val (deltas, answer) = streamTurn(client).unsafeRunSync()
    deltas.size should be > 1
    deltas.mkString shouldBe Answer
    answer shouldBe Answer
    client.calls.size shouldBe 1
    client.calls.head.streamed shouldBe true
  }

  it should "hand each delta to the callback as it arrives, in order" in {
    val seen        = Vector.newBuilder[String]
    val (deltas, _) = streamTurn(scripted, delta => IO(seen.addOne(delta)).void).unsafeRunSync()
    deltas should not be empty
    seen.result() shouldBe deltas
  }
}
