package org.llm4s.agent.graph.toolloop

import org.llm4s.llmconnect.model.ContentPart
import org.llm4s.media.{ MediaSource, MediaType }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.net.URI

class InlineMediaEvictionSpec extends AnyFlatSpec with Matchers {

  private val bound = 4096L

  private def inlineImage(size: Int, fill: Byte = 1): ContentPart =
    ContentPart
      .image(MediaSource.Inline(IArray.fill[Byte](size)(fill)), MediaType.Png)
      .fold(e => fail(e.message), identity)

  private def inlinePdf(size: Int): ContentPart =
    ContentPart
      .document(MediaSource.Inline(IArray.fill[Byte](size)(2)), MediaType.Pdf)
      .fold(e => fail(e.message), identity)

  private val urlImage: ContentPart =
    ContentPart
      .image(MediaSource.Url(URI.create("https://example.com/chart.png")), MediaType.Png)
      .fold(e => fail(e.message), identity)

  private val imageGone =
    ContentPart.Text("[image (inline, image/png) removed: the thread keeps at most 4096 bytes of inline media]")

  // Three distinct 10-byte images, so a test can tell which one was kept.
  private val first  = inlineImage(10, 1)
  private val second = inlineImage(10, 2)
  private val third  = inlineImage(10, 3)

  "InlineMediaEviction.placeholder" should "name an image's kind and the bound" in {
    InlineMediaEviction.placeholder(inlineImage(3), bound) shouldBe imageGone
  }

  it should "name a document's kind and the bound" in {
    InlineMediaEviction.placeholder(inlinePdf(3), 100L) shouldBe
      ContentPart.Text(
        "[document (inline, application/pdf) removed: the thread keeps at most 100 bytes of inline media]"
      )
  }

  "InlineMediaEviction.evict" should "replace nothing when there is no excess" in {
    val parts = Vector(first, second)
    InlineMediaEviction.evict(parts, excess = 0L, bound) shouldBe ((parts, 0L))
  }

  it should "replace parts first to last until the excess is freed" in {
    InlineMediaEviction.evict(Vector(first, second, third), excess = 15L, bound) shouldBe
      ((Vector(imageGone, imageGone, third), 20L))
  }

  it should "stop as soon as exactly the excess is freed" in {
    InlineMediaEviction.evict(Vector(first, second, third), excess = 10L, bound) shouldBe
      ((Vector(imageGone, second, third), 10L))
  }

  it should "replace another part when one byte is still owed" in {
    InlineMediaEviction.evict(Vector(first, second, third), excess = 11L, bound) shouldBe
      ((Vector(imageGone, imageGone, third), 20L))
  }

  it should "keep text parts and media by URL, and not count them as freed" in {
    val note  = ContentPart.Text("caption")
    val parts = Vector(note, urlImage, first, ContentPart.Text("between"), second, third)
    InlineMediaEviction.evict(parts, excess = 15L, bound) shouldBe
      ((Vector(note, urlImage, imageGone, ContentPart.Text("between"), imageGone, third), 20L))
  }

  it should "replace every inline part when the excess is larger than all of them" in {
    val pdf              = inlinePdf(7)
    val parts            = Vector(first, ContentPart.Text("keep"), pdf, urlImage)
    val (evicted, freed) = InlineMediaEviction.evict(parts, excess = 1000L, bound)
    freed shouldBe 17L
    evicted shouldBe Vector(imageGone, ContentPart.Text("keep"), InlineMediaEviction.placeholder(pdf, bound), urlImage)
  }

  it should "keep every part in its position" in {
    val parts        = Vector(ContentPart.Text("a"), first, ContentPart.Text("b"), second, ContentPart.Text("c"))
    val (evicted, _) = InlineMediaEviction.evict(parts, excess = 5L, bound)
    evicted.size shouldBe parts.size
    evicted shouldBe Vector(ContentPart.Text("a"), imageGone, ContentPart.Text("b"), second, ContentPart.Text("c"))
  }

  it should "return an empty vector for no parts" in {
    InlineMediaEviction.evict(Vector.empty, excess = 10L, bound) shouldBe ((Vector.empty, 0L))
  }
}
