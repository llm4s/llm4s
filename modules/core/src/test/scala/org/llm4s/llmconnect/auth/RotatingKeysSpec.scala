package org.llm4s.llmconnect.auth

import org.llm4s.security.KnownSecrets
import org.llm4s.util.Redaction
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant
import scala.concurrent.duration.*

/** Keys a rotating source holds stay scrubbed: through rotations in the grace window, and past the registry cap (#3103). */
class RotatingKeysSpec extends AnyFlatSpec with Matchers {

  private def scrubbed(k: String): Boolean = !Redaction.scrubKnown(s"error echoing $k").contains(k)

  "RotatingKeys" should "keep the current and in-grace keys registered when more than Cap other tokens arrive" in
    KnownSecrets.isolated {
      val clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
      val keys  = new ApiKeyProvider.RotatingKeys(clock)
      keys.key("sk-rotating-previous-0001")
      clock.advance(1.minute)
      keys.key("sk-rotating-current-00002")
      (0 to KnownSecrets.Cap + 10).foreach(i => KnownSecrets.register(f"tok-filler-$i%08d", KnownSecrets.Kind.Token))
      scrubbed("sk-rotating-current-00002") shouldBe true
      scrubbed("sk-rotating-previous-0001") shouldBe true
      scrubbed("tok-filler-00000000") shouldBe false // a plain token is still evicted by the cap
    }

  it should "forget a replaced key once its grace has passed, at the next rotation" in KnownSecrets.isolated {
    val clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
    val keys  = new ApiKeyProvider.RotatingKeys(clock)
    keys.key("sk-rotating-old-key-0001")
    keys.key("sk-rotating-new-key-0002")
    clock.advance(ApiKeyProvider.RotatingKeys.Grace + 1.second)
    keys.key("sk-rotating-next-key-003")
    scrubbed("sk-rotating-old-key-0001") shouldBe false
    scrubbed("sk-rotating-new-key-0002") shouldBe true // replaced just now: within its grace
    scrubbed("sk-rotating-next-key-003") shouldBe true
  }
}
