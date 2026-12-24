package org.llm4s.agent.graph.postgres

import org.llm4s.agent.graph.{ RelayFrame, RelayRoute, RelaySettings, ThreadId }
import org.llm4s.error.ValidationError
import org.scalatest.{ EitherValues, OptionValues }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration.*
import scala.util.Random

/** How a relayed frame is cut into PostgreSQL notifications and put together again (RFC 0015, section 8, slice R3). */
class RelayPartSpec extends AnyFlatSpec with Matchers with EitherValues with OptionValues {

  private val route = RelayRoute.of(ThreadId("customer-42"))

  private def frame(text: String): RelayFrame = RelayFrame(route, ujson.Obj("text" -> text))

  private class Fixture(settings: RelaySettings = RelaySettings.default) {
    var now   = 0L
    val parts = new RelayParts(settings.holdFor, RelayParts.longest(settings), () => now)

    /** What the parts say once they have all arrived, sent and read as payloads. */
    def join(arriving: Seq[RelayPart]): Seq[ujson.Value] =
      arriving.flatMap(p => parts.add(RelayPart.parse(p.payload).value)).map(ujson.read(_))
  }

  "A frame" should "be one notification when it fits one, and as many as it takes when it does not" in {
    RelayPart.of(frame("short")) should have size 1
    val long = frame("x" * 50000)
    val cut  = RelayPart.of(long)
    cut should have size 8
    cut.map(_.index) shouldBe (1 to 8)
    cut.map(_.group).distinct should have size 1
    RelayPart.of(long).head.group should not be cut.head.group
    // PostgreSQL's bound is in bytes, and a payload must stay under it
    cut.map(_.payload.getBytes("UTF-8").length).max should be < 8000
    new Fixture().join(cut) shouldBe Seq(long.envelope)
  }

  it should "arrive as it was sent, whatever its text" in {
    val texts = Seq("", "naïve café", "日本語" * 4000, "\u0000\u0001", "\ud83d\ude00" * 3000, "a:b:c", "\n\"\\", "\ud800")
    texts.foreach { text =>
      val cut = RelayPart.of(frame(text))
      // no byte past ASCII, whatever the database's encoding, and no NUL, which it refuses
      cut.foreach(_.payload.forall(c => c > 0 && c < 128) shouldBe true)
      new Fixture().join(cut) shouldBe Seq(ujson.Obj("text" -> text))
    }
  }

  it should "say in plain only its route, a random group and its place" in {
    val part = RelayPart.of(frame("hello")).head
    (part.payload should fullyMatch).regex(s"""1:${route.value}:[0-9a-f]{16}:1:1:\\{"text":"hello"\\}""")
    (part.payload should not).include("customer")
  }

  "Parts" should "be put together in any order, beside those of other frames" in {
    val f      = new Fixture
    val frames = (1 to 5).map(i => frame(s"$i" * 20000))
    val cut    = new Random(7).shuffle(frames.flatMap(RelayPart.of))
    f.join(cut).toSet shouldBe frames.map(_.envelope).toSet
    f.parts.held shouldBe 0
  }

  it should "give nothing when one is lost, and be let go after holdFor" in {
    val f   = new Fixture
    val cut = RelayPart.of(frame("x" * 20000))
    f.join(cut.tail) shouldBe empty
    f.parts.held should be > 0L
    f.now += 2.seconds.toNanos + 1
    // the next one to arrive finds them too old, and the lost one comes too late
    f.join(RelayPart.of(frame("next"))) shouldBe Seq(frame("next").envelope)
    f.parts.held shouldBe 0
    f.join(Seq(cut.head)) shouldBe empty
  }

  it should "not be mixed with parts of another frame that claim their group" in {
    val f      = new Fixture
    val cut    = RelayPart.of(frame("x" * 20000))
    val forged = RelayPart.of(frame("y" * 20000)).map(_.copy(group = cut.head.group))
    // another count, another route, and one whose place is taken already
    f.join(Seq(cut(0), forged(1).copy(count = 4), forged(1).copy(route = RelayRoute.of(ThreadId("other"))), forged(0)))
    f.join(cut.tail) shouldBe Seq(frame("x" * 20000).envelope)
  }

  it should "be kept only up to a bound, however many frames are never completed" in {
    val settings = RelaySettings.default.withMaxEventBytes(4096)
    val f        = new Fixture(settings)
    val bound    = RelayParts.longest(settings) * 8
    (1 to 1000).foreach { _ =>
      f.join(RelayPart.of(frame("x" * 20000)).tail) shouldBe empty
      f.parts.held should be <= bound
    }
    // and one that is completed at once still gets through
    f.join(RelayPart.of(frame("y" * 20000))) shouldBe Seq(frame("y" * 20000).envelope)
  }

  it should "be kept only up to that bound when each is tiny too" in {
    val settings = RelaySettings.default
    val f        = new Fixture(settings)
    val most     = RelayParts.longest(settings) * 8 / RelayParts.PartOverhead
    (1 to 100000).foreach(n => f.parts.add(RelayPart(route, f"$n%016x", 1, 2, "x")) shouldBe None)
    f.parts.incomplete.toLong should be <= most
    f.parts.incomplete should be > 0
    // what is let go is let go whole
    f.now = settings.holdFor.toNanos + 1
    f.join(RelayPart.of(frame("on time"))) should have size 1
    (f.parts.incomplete, f.parts.held) shouldBe (0, 0L)
  }

  it should "be refused when they claim more than any frame takes" in {
    val f    = new Fixture
    val part = RelayPart.of(frame("x" * 20000)).head
    f.join(Seq(part.copy(count = 999999))) shouldBe empty
    f.parts.held shouldBe 0
  }

  "The longest frame a run sends" should "still be taken, in the worst text, and sealed" in {
    val settings = RelaySettings.default
    // each two bytes of its JSON become six characters
    val plain = ujson.write(ujson.Str("é" * (settings.maxEventBytes / 2)), escapeUnicode = true)
    plain.length.toLong should be <= RelayParts.longest(settings)
    val sealedLength = (settings.maxEventBytes + 4096) * 4L / 3
    sealedLength should be <= RelayParts.longest(settings)
  }

  "A payload this build did not write" should "be no part" in {
    val good = RelayPart.of(frame("a")).head.payload
    RelayPart.parse(good) should not be empty
    val group = "0" * 16
    Seq(
      "",
      "hello",
      good.replaceFirst("1:", "2:"),
      s"1:NOTAROUTE0000000:$group:1:1:x",
      s"1:${route.value}:$group:0:1:x",
      s"1:${route.value}:$group:2:1:x",
      s"1:${route.value}:$group:1:1:",
      s"1:${route.value}:$group:1:99999999999:x",
      s"1:${route.value}:$group:-1:1:x",
      s"1:${route.value}:$group:1:1:${"x" * 7001}"
    ).foreach(payload => withClue(payload.take(60))(RelayPart.parse(payload) shouldBe None))
  }

  "PostgresRelaySettings" should "default as the RFC says, and refuse a value out of range" in {
    val d = PostgresRelaySettings.default
    (d.queueGuard, d.silenceWarn) shouldBe (0.25, 1.minute)
    d.withQueueGuard(1).withSilenceWarn(1.second).queueGuard shouldBe 1.0
    Seq(0.0, -1.0, 1.01, Double.NaN).foreach { guard =>
      an[IllegalArgumentException] should be thrownBy d.withQueueGuard(guard)
      PostgresRelaySettings.of(queueGuard = guard).left.value shouldBe a[ValidationError]
    }
    PostgresRelaySettings.of(silenceWarn = 1.millisecond).left.value.message should include("silenceWarn")
  }
}
