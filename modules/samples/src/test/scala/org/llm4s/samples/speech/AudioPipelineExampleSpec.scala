package org.llm4s.samples.speech

import org.llm4s.error.ProcessingError
import org.llm4s.speech.AudioMeta
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.file.{ Files, Path }
import scala.util.Try

/** The sample, run for real in a temporary directory. Its input is computed, so every fact below is exact. */
class AudioPipelineExampleSpec extends AnyFlatSpec with Matchers {

  import AudioPipelineExample._

  private def withReport(test: (Report, Path) => Any): Unit = {
    val dir     = Files.createTempDirectory("llm4s-audio-sample-spec")
    val outcome = Try(test(AudioPipelineExample.run(dir).fold(e => fail(e.formatted), identity), dir))
    Files.deleteIfExists(dir.resolve(WavFileName))
    Files.delete(dir)
    outcome.fold(error => throw error, _ => ())
  }

  /** The 16-bit little-endian sample at `index`, counting every channel's sample. */
  private def sample(bytes: Array[Byte], index: Int): Int =
    ((bytes(2 * index + 1) << 8) | (bytes(2 * index) & 0xff)).toShort.toInt

  "toneWithSilence" should "be two seconds of 16-bit stereo at 44.1 kHz" in {
    val (bytes, meta) = toneWithSilence()
    meta shouldBe AudioMeta(44100, 2, 16)
    bytes.length shouldBe 2 * 44100 * 2 * 2
    seconds((bytes, meta)) shouldBe 2.0
  }

  it should "be silent for half a second, then the tone, written little-endian on both channels" in {
    val (bytes, _) = toneWithSilence()
    val silence    = 22050
    (0 until silence * 2).forall(i => sample(bytes, i) == 0) shouldBe true
    (0 until silence * 2).forall(i => sample(bytes, (silence + 44100) * 2 + i) == 0) shouldBe true

    // Frame 25 of the tone: sin(2 pi 440 25 / 44100) at half of full scale.
    val expected = (math.sin(2 * math.Pi * 440 * 25 / 44100.0) * Short.MaxValue / 2).round.toInt
    expected should be > 10000
    sample(bytes, (silence + 25) * 2) shouldBe expected
    sample(bytes, (silence + 25) * 2 + 1) shouldBe expected
  }

  "AudioPipelineExample" should "accept the input in both checks" in withReport { (report, _) =>
    report.dataCheck.map(_._1.toSeq) shouldBe Right(report.input._1.toSeq)
    report.formatCheck shouldBe Right(InputMeta)
  }

  it should "make the audio mono, 16 kHz and shorter, trimming the silence" in withReport { (report, _) =>
    val (bytes, meta) = report.processed
    meta shouldBe AudioMeta(TargetRate, 1, 16)
    bytes.length should be < report.input._1.length
    // The tone alone is one second, and trimming drops only its quietest edge samples. How many depends on the JDK's
    // resampler (Java Sound), so allow a millisecond either way.
    seconds(report.processed) should ((be < ToneSeconds + 0.001).and(be > ToneSeconds - 0.001))
    report.processedCheck shouldBe Right(meta)
  }

  it should "return the too-short filter's failure as a Left" in withReport { (report, _) =>
    report.tooShort shouldBe a[ProcessingError]
    report.tooShort.message should include(s"Need at least $MinimumDuration s of audio")
  }

  it should "read back from the WAV file exactly what it wrote, and delete the file" in withReport { (report, dir) =>
    report.readBack._2 shouldBe report.processed._2
    report.readBack._1.toSeq shouldBe report.processed._1.toSeq
    report.wavFile shouldBe dir.resolve(WavFileName)
    Files.exists(report.wavFile) shouldBe false
  }

  it should "print every step" in withReport { (report, _) =>
    val lines = render(report)
    Seq(
      "1. Input",
      "2. sttValidator (bytes):          passed (352800 bytes)",
      "STTMetadataValidator (format): passed (44100 Hz, 2 channel(s), 16-bit)",
      "3. sttPreprocessor(16000)",
      "STTMetadataValidator again:    passed (16000 Hz, 1 channel(s), 16-bit)",
      "4. A filter wanting 2.0 s",
      "5. WAV round trip"
    ).foreach(step => lines.exists(_.contains(step)) shouldBe true)
  }

  "checkData" should "reject empty audio and a partial frame" in {
    val (bytes, meta) = toneWithSilence()
    checkData((Array.emptyByteArray, meta)).isLeft shouldBe true
    checkData((bytes.dropRight(1), meta)).isLeft shouldBe true
    checkData((bytes, meta)).isRight shouldBe true
  }

  "checkFormat" should "reject audio that is not 16-bit, or sampled above 48 kHz" in {
    checkFormat(InputMeta.copy(bitDepth = 8)).isLeft shouldBe true
    checkFormat(InputMeta.copy(sampleRate = 96000)).isLeft shouldBe true
    checkFormat(InputMeta) shouldBe Right(InputMeta)
  }
}
