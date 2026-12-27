package org.llm4s.llmconnect.utils

import org.scalatest.funsuite.AnyFunSuite
import scala.concurrent.duration.*
import org.scalatest.matchers.should.Matchers

class ChunkingUtilsSpec extends AnyFunSuite with Matchers {

  // ================================= TEXT CHUNKING =================================

  test("chunkText should split text into chunks of specified size") {
    val text   = "Hello World"
    val chunks = ChunkingUtils.chunkText(text, size = 5, overlap = 0)
    chunks shouldBe Seq("Hello", " Worl", "d")
  }

  test("chunkText should handle overlap correctly") {
    val text   = "ABCDEFGHIJ"
    val chunks = ChunkingUtils.chunkText(text, size = 4, overlap = 2)
    // ABCD, then from 2: CDEF, from 4: EFGH, from 6: GHIJ, which reaches the end: no IJ, which GHIJ holds (#4414)
    chunks shouldBe Seq("ABCD", "CDEF", "EFGH", "GHIJ")
  }

  test("chunkText gives a text shorter than the size one chunk, whatever the overlap (#4414)") {
    val text = "a" * 750
    // the default ChunkingConfig: 800 target, 150 overlap
    ChunkingUtils.chunkText(text, size = 800, overlap = 150) shouldBe Seq(text)
  }

  test("chunkText ends at the first chunk that reaches the end of the text, never one inside the one before (#4414)") {
    for {
      length  <- 0 to 40
      size    <- 1 to 12
      overlap <- 0 until size
    } {
      val text  = "x" * length
      val spans = ChunkingUtils.chunkSpans(text, size, overlap)
      withClue(s"length=$length size=$size overlap=$overlap spans=$spans: ") {
        spans.dropRight(1).foreach { case (_, end) => end should be < length }
        spans.lastOption.foreach { case (_, end) => end shouldBe length }
        spans.zip(spans.drop(1)).foreach { case ((s1, e1), (s2, e2)) =>
          s2 should be > s1
          e2 should be > e1
        }
        spans.map { case (s, e) => e - s }.foreach(_ should be <= size)
      }
    }
  }

  test("chunkText should return single chunk for text smaller than size") {
    val text   = "Hi"
    val chunks = ChunkingUtils.chunkText(text, size = 10, overlap = 0)
    chunks shouldBe Seq("Hi")
  }

  test("chunkText should handle empty text") {
    val chunks = ChunkingUtils.chunkText("", size = 5, overlap = 0)
    chunks shouldBe Seq.empty
  }

  test("chunkText should handle text exactly equal to chunk size") {
    val text   = "12345"
    val chunks = ChunkingUtils.chunkText(text, size = 5, overlap = 0)
    chunks shouldBe Seq("12345")
  }

  test("chunkText should throw for invalid size") {
    an[IllegalArgumentException] should be thrownBy {
      ChunkingUtils.chunkText("test", size = 0, overlap = 0)
    }
  }

  test("chunkText should throw for overlap >= size") {
    an[IllegalArgumentException] should be thrownBy {
      ChunkingUtils.chunkText("test", size = 5, overlap = 5)
    }
  }

  test("chunkText should throw for negative overlap") {
    an[IllegalArgumentException] should be thrownBy {
      ChunkingUtils.chunkText("test", size = 5, overlap = -1)
    }
  }

  // ================================= AUDIO CHUNKING =================================

  test("chunkAudio should window audio samples correctly") {
    val samples    = Array.fill(100)(0.5f)
    val sampleRate = 10 // 10 samples per second
    val chunks     = ChunkingUtils.chunkAudio(samples, sampleRate, window = 5.seconds, overlapRatio = 0.0)
    // 100 samples, 5 second window at 10 samples/sec = 50 samples per window
    chunks.length shouldBe 2
    chunks.head.length shouldBe 50
    chunks(1).length shouldBe 50
  }

  test("chunkAudio should pad final window when requested") {
    val samples    = Array.fill(75)(0.5f)
    val sampleRate = 10
    val chunks =
      ChunkingUtils.chunkAudio(samples, sampleRate, window = 5.seconds, overlapRatio = 0.0, padToWindow = true)
    // 75 samples, 50 per window
    // First window: 0-50, second would be 50-75 (25 samples), padded to 50
    chunks.length shouldBe 2
    chunks.head.length shouldBe 50
    chunks(1).length shouldBe 50 // Padded
    // Last 25 elements of second chunk should be zeros
    chunks(1).takeRight(25).forall(_ == 0.0f) shouldBe true
  }

  test("chunkAudio should handle overlap correctly") {
    val samples    = Array.fill(100)(0.5f)
    val sampleRate = 10
    val chunks     = ChunkingUtils.chunkAudio(samples, sampleRate, window = 5.seconds, overlapRatio = 0.5)
    // 50 samples per window, 50% overlap = 25 step
    // Windows at: 0-50, 25-75, 50-100, which reaches the end: no 75-100, which 50-100 holds (#4414)
    chunks.length shouldBe 3
  }

  test("chunkAudio should throw for invalid sample rate") {
    an[IllegalArgumentException] should be thrownBy {
      ChunkingUtils.chunkAudio(Array(0.5f), sampleRate = 0, window = 1.seconds, overlapRatio = 0.0)
    }
  }

  test("chunkAudio should throw for invalid window") {
    an[IllegalArgumentException] should be thrownBy {
      ChunkingUtils.chunkAudio(Array(0.5f), sampleRate = 10, window = 0.seconds, overlapRatio = 0.0)
    }
  }

  test("chunkAudio should throw for invalid overlap ratio") {
    an[IllegalArgumentException] should be thrownBy {
      ChunkingUtils.chunkAudio(Array(0.5f), sampleRate = 10, window = 1.seconds, overlapRatio = 1.0)
    }
  }

  // ================================= VIDEO CHUNKING =================================

  test("chunkVideo should split frames into clips") {
    val frames = (1 to 100).toSeq
    val clips  = ChunkingUtils.chunkVideo(frames, fps = 10, clip = 5.seconds, overlapRatio = 0.0)
    // 100 frames, 10 fps, 5 second clips = 50 frames per clip
    clips.length shouldBe 2
    clips.head.length shouldBe 50
    clips(1).length shouldBe 50
  }

  test("chunkVideo should handle overlap correctly") {
    val frames = (1 to 100).toSeq
    val clips  = ChunkingUtils.chunkVideo(frames, fps = 10, clip = 5.seconds, overlapRatio = 0.5)
    // 50 frames per clip, 50% overlap = 25 frame step
    // Clips at: 0-50, 25-75, 50-100, which reaches the end: no 75-100, which 50-100 holds (#4414)
    clips.length shouldBe 3
  }

  test("chunkVideo should handle fewer frames than clip size") {
    val frames = (1 to 20).toSeq
    val clips  = ChunkingUtils.chunkVideo(frames, fps = 10, clip = 5.seconds, overlapRatio = 0.0)
    clips.length shouldBe 1
    clips.head.length shouldBe 20
  }

  test("chunkVideo should throw for invalid fps") {
    an[IllegalArgumentException] should be thrownBy {
      ChunkingUtils.chunkVideo(Seq(1), fps = 0, clip = 1.seconds, overlapRatio = 0.0)
    }
  }

  test("chunkVideo should throw for invalid clip") {
    an[IllegalArgumentException] should be thrownBy {
      ChunkingUtils.chunkVideo(Seq(1), fps = 10, clip = 0.seconds, overlapRatio = 0.0)
    }
  }

  test("chunkAudio and chunkVideo end at the first window that reaches the end, padded or not (#4414)") {
    val samples = Array.tabulate(10)(_.toFloat)
    // 4 samples a window, a step of 2: 0-4, 2-6, 4-8, 6-10, and nothing after 6-10
    ChunkingUtils.chunkAudio(samples, 1, 4.seconds, 0.5, padToWindow = true).map(_.toSeq) shouldBe
      Seq(Seq(0f, 1f, 2f, 3f), Seq(2f, 3f, 4f, 5f), Seq(4f, 5f, 6f, 7f), Seq(6f, 7f, 8f, 9f))
    ChunkingUtils.chunkAudio(samples, 1, 4.seconds, 0.5, padToWindow = false).map(_.length) shouldBe Seq(4, 4, 4, 4)
    // a last window short of the end is still padded, and is the last
    ChunkingUtils.chunkAudio(samples.take(9), 1, 4.seconds, 0.5, padToWindow = true).map(_.toSeq).last shouldBe
      Seq(6f, 7f, 8f, 0f)
    ChunkingUtils.chunkVideo(0 until 10, 1, 4.seconds, 0.5) shouldBe
      Seq(0 until 4, 2 until 6, 4 until 8, 6 until 10)
  }

  test("chunkVideo handles generic types") {
    case class Frame(data: String)
    val frames = Seq(Frame("a"), Frame("b"), Frame("c"))
    val clips  = ChunkingUtils.chunkVideo(frames, fps = 1, clip = 2.seconds, overlapRatio = 0.0)
    clips.length shouldBe 2
    clips.head shouldBe Seq(Frame("a"), Frame("b"))
    clips(1) shouldBe Seq(Frame("c"))
  }
}
