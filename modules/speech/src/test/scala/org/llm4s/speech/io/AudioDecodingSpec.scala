package org.llm4s.speech.io

import org.llm4s.error.ValidationError
import org.llm4s.speech.{ AudioInput, AudioMeta, EndlessStream }
import org.llm4s.speech.processing.{ AudioInputExtractors, AudioPreprocessing }
import org.llm4s.speech.stt.STTError
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.io.ByteArrayInputStream
import java.nio.{ ByteBuffer, ByteOrder }
import java.nio.file.Files

/** One decoder for every engine's input (#3143), over a RIFF reader that walks the chunks (#3144). */
class AudioDecodingSpec extends AnyFlatSpec with Matchers with EitherValues {

  private def le(size: Int)(fill: ByteBuffer => Unit): Array[Byte] = {
    val b = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
    fill(b)
    b.array()
  }

  private def chunk(id: String, body: Array[Byte]): Array[Byte] = {
    val pad = if (body.length % 2 == 1) Array[Byte](0) else Array.emptyByteArray
    id.getBytes("US-ASCII") ++ le(4)(_.putInt(body.length)) ++ body ++ pad
  }

  private def fmt(tag: Int, channels: Int, rate: Int, bits: Int, extensibleSubTag: Option[Int] = None): Array[Byte] = {
    val block = channels * bits / 8
    val base = le(16) { b =>
      b.putShort(tag.toShort).putShort(channels.toShort).putInt(rate).putInt(rate * block).putShort(block.toShort)
      b.putShort(bits.toShort): Unit
    }
    val body = extensibleSubTag.fold(base)(sub =>
      base ++ le(24)(b => b.putShort(22.toShort).putShort(bits.toShort).putInt(3).putShort(sub.toShort): Unit)
    )
    chunk("fmt ", body)
  }

  private def wav(chunks: Array[Byte]*): Array[Byte] = {
    val body = "WAVE".getBytes("US-ASCII") ++ chunks.reduce(_ ++ _)
    "RIFF".getBytes("US-ASCII") ++ le(4)(_.putInt(body.length)) ++ body
  }

  private def withTemp[A](suffix: String)(f: java.nio.file.Path => A): A = {
    val file = Files.createTempFile("llm4s-decoding", suffix)
    scala.util.Using.resource(new AutoCloseable { def close(): Unit = Files.deleteIfExists(file): Unit })(_ => f(file))
  }

  private def pcm16(samples: Short*): Array[Byte] = le(samples.size * 2)(b => samples.foreach(b.putShort))

  private def samples16(bytes: Array[Byte]): Seq[Int] =
    bytes.grouped(2).map(p => ((p(0) & 0xff) | (p(1) << 8)).toShort.toInt).toSeq

  "AudioDecoding.parseWav" should "skip LIST and fact chunks before data and read the format from fmt" in {
    val data = pcm16(100, -200, 300, -400)
    val bytes = wav(
      chunk("LIST", "INFOISFTabc".getBytes("US-ASCII")),
      fmt(1, 2, 22050, 16),
      chunk("fact", le(4)(_.putInt(2))),
      chunk("data", data)
    )
    val pcm = AudioDecoding.parseWav(bytes).get.value
    pcm.meta shouldBe AudioMeta(22050, 2, 16)
    pcm.data shouldBe data
  }

  it should "read an extensible fmt chunk by its sub-format" in {
    val data = pcm16(1, 2, 3)
    AudioDecoding.parseWav(wav(fmt(0xfffe, 1, 16000, 16, Some(1)), chunk("data", data))).get.value.data shouldBe data
  }

  it should "convert 32-bit float, 8-bit, 24-bit and 32-bit integer data to 16-bit at the same amplitude" in {
    val float = le(8)(b => b.putFloat(0.5f).putFloat(-1.0f): Unit)
    samples16(AudioDecoding.parseWav(wav(fmt(3, 1, 8000, 32), chunk("data", float))).get.value.data) shouldBe
      Seq(16384, -32767)
    val eight = Array[Byte](128.toByte, 255.toByte, 0)
    samples16(AudioDecoding.parseWav(wav(fmt(1, 1, 8000, 8), chunk("data", eight))).get.value.data) shouldBe
      Seq(0, 127 << 8, -32768)
    val twentyFour = Array[Byte](0x11, 0x00, 0x40, 0x22, 0x00, 0xc0.toByte) // 0x400011, 0xC00022
    samples16(AudioDecoding.parseWav(wav(fmt(1, 1, 8000, 24), chunk("data", twentyFour))).get.value.data) shouldBe
      Seq(0x4000, -0x4000)
    val thirtyTwo = le(4)(_.putInt(0x12345678))
    samples16(AudioDecoding.parseWav(wav(fmt(1, 1, 8000, 32), chunk("data", thirtyTwo))).get.value.data) shouldBe
      Seq(0x1234)
  }

  it should "refuse a format it cannot decode, and a WAV with no fmt or data chunk, naming why" in {
    AudioDecoding.parseWav(wav(fmt(85, 1, 8000, 16), chunk("data", pcm16(1)))).get.left.value.message should
      include("format tag 85")
    AudioDecoding.parseWav(wav(chunk("data", pcm16(1)))).get.left.value.message should include("before the fmt")
    AudioDecoding.parseWav(wav(fmt(1, 1, 8000, 16))).get.left.value.message should include("no data chunk")
    AudioDecoding.parseWav(pcm16(1, 2, 3)) shouldBe None
  }

  "AudioDecoding.decode" should "treat non-WAV bytes and streams as 16-bit PCM at the declared format" in {
    val raw = pcm16(5, 6, 7, 8)
    AudioDecoding.decode(AudioInput.BytesAudio(raw, 24000)).value.data shouldBe raw
    AudioDecoding.decode(AudioInput.StreamAudio(new ByteArrayInputStream(raw), 8000, 2)).value.meta shouldBe
      AudioMeta(8000, 2, 16)
    AudioDecoding.decode(AudioInput.BytesAudio(Array[Byte](1, 2, 3), 24000)).left.value shouldBe a[ValidationError]
  }

  it should "parse a WAV given as bytes, and refuse a file that is not WAV" in {
    val data = pcm16(9, 10)
    val parsed =
      AudioDecoding.decode(AudioInput.BytesAudio(wav(fmt(1, 1, 44100, 16), chunk("data", data)), 16000)).value
    parsed.data shouldBe data
    parsed.meta shouldBe AudioMeta(44100, 1, 16)
    withTemp(".mp3") { mp3 =>
      Files.write(mp3, Array[Byte](0x49, 0x44, 0x33, 4, 0, 0))
      AudioDecoding.decode(AudioInput.FileAudio(mp3)).left.value shouldBe a[STTError.UnsupportedFormat]
    }
  }

  "AudioDecoding.uploadBytes" should "give raw PCM - what every TTS client returns - a WAV header" in {
    val raw  = pcm16(1, 2, 3, 4)
    val wavB = AudioDecoding.uploadBytes(AudioInput.BytesAudio(raw, 24000)).value
    AudioDecoding.isWav(wavB) shouldBe true
    val parsed = AudioDecoding.parseWav(wavB).get.value
    parsed.data shouldBe raw
    parsed.meta shouldBe AudioMeta(24000, 1, 16)
  }

  "WavFileGenerator.readWavFile" should "return only the samples of a WAV with a LIST chunk, and convert float data" in {
    withTemp(".wav") { file =>
      Files.write(
        file,
        wav(chunk("LIST", "INFOx".getBytes("US-ASCII")), fmt(3, 1, 22050, 32), chunk("data", le(4)(_.putFloat(0.25f))))
      )
      val audio = WavFileGenerator.readWavFile(file).value
      audio.meta shouldBe AudioMeta(22050, 1, 16)
      samples16(audio.data) shouldBe Seq(8192)
    }
  }

  "AudioInputExtractors" should "read a file's format from its header instead of assuming 44.1 kHz stereo" in {
    withTemp(".wav") { file =>
      Files.write(file, wav(fmt(1, 1, 16000, 16), chunk("data", pcm16(1, 2))))
      AudioInputExtractors.MetadataExtractor.process(AudioInput.FileAudio(file)).value shouldBe AudioMeta(16000, 1, 16)
      AudioInputExtractors.BytesExtractor.process(AudioInput.FileAudio(file)).value._1 shouldBe pcm16(1, 2)
    }
  }

  "AudioPreprocessing" should "refuse to downmix or trim audio that is not 16-bit, instead of corrupting it" in {
    val stereo8 = Array.fill[Byte](8)(10)
    AudioPreprocessing.toMono(stereo8, AudioMeta(8000, 2, 8)).left.value shouldBe a[ValidationError]
    AudioPreprocessing.toMono(Array.fill[Byte](12)(1), AudioMeta(8000, 2, 24)).left.value.message should include(
      "24-bit"
    )
    AudioPreprocessing.trimSilence(stereo8, AudioMeta(8000, 1, 8)).left.value shouldBe a[ValidationError]
  }

  "A StreamAudio" should "be refused once it is longer than the limit, read no further than the limit plus one byte (#4138)" in {
    val limit = 1024L
    Seq[(String, AudioInput => org.llm4s.types.Result[?])](
      "decode"      -> (AudioDecoding.decode(_, limit)),
      "uploadBytes" -> (AudioDecoding.uploadBytes(_, limit))
    ).foreach { case (method, read) =>
      withClue(s"$method: ") {
        val stream = new EndlessStream
        val error  = read(AudioInput.StreamAudio(stream, 8000)).left.value
        error shouldBe a[ValidationError]
        error.message should include(s"longer than $limit bytes")
        stream.bytesRead shouldBe limit + 1
      }
    }
  }

  it should "still be read when it is exactly the limit (#4138)" in {
    val raw = Array.fill[Byte](1024)(3)
    AudioDecoding.decode(AudioInput.StreamAudio(new ByteArrayInputStream(raw), 8000), 1024L).value.data shouldBe raw
    AudioDecoding
      .uploadBytes(AudioInput.StreamAudio(new ByteArrayInputStream(raw), 8000), 1024L)
      .value
      .drop(44) shouldBe raw
  }

  it should "be read up to 256 MiB when the engine names no limit (#4138)" in {
    AudioDecoding.MaxStreamBytes shouldBe 256L * 1024 * 1024
  }
}
