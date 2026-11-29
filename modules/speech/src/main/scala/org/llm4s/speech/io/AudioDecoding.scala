package org.llm4s.speech.io

import org.llm4s.error.ValidationError
import org.llm4s.speech.{ AudioInput, AudioMeta }
import org.llm4s.speech.stt.STTError
import org.llm4s.types.Result
import org.llm4s.syntax.toResult

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import scala.util.Try

/**
 * The one step that turns an [[org.llm4s.speech.AudioInput AudioInput]] into PCM and its format, shared by every
 * speech-to-text backend (#3143), and the RIFF/WAVE reader under it (#3144).
 *
 * The rule, for every engine:
 *  - Bytes that start with a RIFF/WAVE header are a WAV file. Its chunks are walked (a `LIST`, `fact` or other chunk
 *    before `data`, an extensible `fmt ` chunk, the pad byte after an odd-sized chunk), and the format is read from
 *    `fmt `, never assumed.
 *  - Other `BytesAudio` and `StreamAudio` bytes are raw 16-bit little-endian PCM at the declared `sampleRate` and
 *    `numChannels`: what every TTS client returns in `GeneratedAudio.data`.
 *  - A `FileAudio` must be a WAV file to be decoded; a cloud engine that takes other containers (MP3, FLAC ...)
 *    uploads such a file as it is, through [[uploadBytes]].
 *
 * Decoded PCM is always 16-bit signed little-endian: 8-bit (unsigned), 24- and 32-bit integer and 32-bit float WAV
 * data is converted, so the preprocessing steps, which work on 16-bit samples, see the right amplitudes.
 */
object AudioDecoding {

  /** 16-bit signed little-endian PCM, interleaved, and its format (`bitDepth` is always 16). */
  final case class Pcm(data: Array[Byte], meta: AudioMeta) {

    /** The audio's length in seconds. */
    def durationSeconds: Double =
      if (meta.sampleRate <= 0 || meta.numChannels <= 0) 0.0
      else data.length.toDouble / (meta.sampleRate.toDouble * meta.numChannels * 2)
  }

  private val FormatPcm        = 1
  private val FormatFloat      = 3
  private val FormatExtensible = 0xfffe

  /** Whether `bytes` start with a RIFF/WAVE header. */
  def isWav(bytes: Array[Byte]): Boolean =
    bytes.length >= 12 && ascii(bytes, 0, 4) == "RIFF" && ascii(bytes, 8, 4) == "WAVE"

  /**
   * The PCM of a WAV file, or `None` when `bytes` is not one. A WAV whose `fmt ` chunk is missing or truncated, has no
   * `data` chunk, or holds a format other than integer PCM (8, 16, 24 or 32 bit) or 32-bit float is a `Left` naming
   * what it found.
   */
  def parseWav(bytes: Array[Byte]): Option[Result[Pcm]] =
    if (!isWav(bytes)) None
    else Some(readChunks(bytes))

  /** The audio of `input` as 16-bit PCM, by the rule above. */
  def decode(input: AudioInput): Result[Pcm] =
    input match {
      case AudioInput.FileAudio(path) =>
        read(Files.readAllBytes(path), s"audio file $path").flatMap { bytes =>
          parseWav(bytes).getOrElse(
            Left(
              STTError.UnsupportedFormat(
                s"$path is not a WAV file; this engine decodes WAV (RIFF) files only",
                Option(path.getFileName).map(_.toString).getOrElse(path.toString),
                List("audio/wav")
              )
            )
          )
        }
      case AudioInput.BytesAudio(bytes, rate, channels) => fromBytes(bytes, rate, channels)
      case AudioInput.StreamAudio(stream, rate, channels) =>
        read(stream.readAllBytes(), "audio stream").flatMap(fromBytes(_, rate, channels))
    }

  /** `pcm` as a canonical 44-byte-header WAV file. */
  def toWav(pcm: Pcm): Result[Array[Byte]] =
    WavFileGenerator.createWavHeader(pcm.data.length, pcm.meta).map(_ ++ pcm.data)

  /**
   * The bytes to upload to an engine that takes a container (a cloud API, the Whisper CLI): a `FileAudio`, or bytes
   * that already are a WAV file, as they are; raw PCM wrapped in the WAV header it lacks, at its declared format.
   */
  def uploadBytes(input: AudioInput): Result[Array[Byte]] =
    input match {
      case AudioInput.FileAudio(path)                   => read(Files.readAllBytes(path), s"audio file $path")
      case AudioInput.BytesAudio(bytes, rate, channels) => asUpload(bytes, rate, channels)
      case AudioInput.StreamAudio(stream, rate, channels) =>
        read(stream.readAllBytes(), "audio stream").flatMap(asUpload(_, rate, channels))
    }

  private def asUpload(bytes: Array[Byte], rate: Int, channels: Int): Result[Array[Byte]] =
    if (isWav(bytes)) Right(bytes) else fromBytes(bytes, rate, channels).flatMap(toWav)

  private def read(bytes: => Array[Byte], what: String): Result[Array[Byte]] =
    Try(bytes).toResult.left.map(e => STTError.InvalidInput(s"Failed to read the $what: ${e.message}"))

  private def fromBytes(bytes: Array[Byte], sampleRate: Int, numChannels: Int): Result[Pcm] =
    parseWav(bytes).getOrElse {
      if (sampleRate <= 0) Left(ValidationError("sampleRate", s"must be positive, was $sampleRate"))
      else if (numChannels <= 0) Left(ValidationError("numChannels", s"must be positive, was $numChannels"))
      else if (bytes.length % (2 * numChannels) != 0)
        Left(
          ValidationError(
            "audio",
            s"raw PCM must be 16-bit frames of $numChannels channel(s) (a multiple of ${2 * numChannels} bytes), " +
              s"was ${bytes.length} bytes"
          )
        )
      else Right(Pcm(bytes, AudioMeta(sampleRate, numChannels, 16)))
    }

  final private case class Fmt(tag: Int, channels: Int, rate: Int, bits: Int)

  private def readChunks(bytes: Array[Byte]): Result[Pcm] = {
    def invalid(why: String): Result[Pcm] =
      Left(STTError.UnsupportedFormat(s"Unreadable WAV file: $why", "wav", List("audio/wav")))

    @scala.annotation.tailrec
    def walk(offset: Long, fmt: Option[Fmt]): Result[Pcm] =
      if (offset + 8 > bytes.length) invalid(if (fmt.isEmpty) "no fmt chunk" else "no data chunk")
      else {
        val at   = offset.toInt
        val id   = ascii(bytes, at, 4)
        val size = le32(bytes, at + 4)
        if (id == "fmt ") {
          if (size < 16 || offset + 8 + 16 > bytes.length) invalid("truncated fmt chunk")
          else {
            val raw = Fmt(le16(bytes, at + 8), le16(bytes, at + 10), le32(bytes, at + 12).toInt, le16(bytes, at + 22))
            // WAVE_FORMAT_EXTENSIBLE carries the real format in the first two bytes of its sub-format GUID.
            val tag =
              if (raw.tag == FormatExtensible && size >= 40 && offset + 8 + 26 <= bytes.length) le16(bytes, at + 32)
              else raw.tag
            walk(offset + 8 + size + (size & 1L), Some(raw.copy(tag = tag)))
          }
        } else if (id == "data") {
          fmt match {
            case None    => invalid("data chunk before the fmt chunk")
            case Some(f) =>
              // A streaming writer may leave the size at 0 or 0xFFFFFFFF: read what the file holds.
              val available = bytes.length - (at + 8)
              val declared  = if (size == 0 || size > available) available.toLong else size
              convert(f, bytes, at + 8, declared.toInt)
          }
        } else walk(offset + 8 + size + (size & 1L), fmt)
      }

    walk(12L, None)
  }

  private def convert(fmt: Fmt, bytes: Array[Byte], from: Int, length: Int): Result[Pcm] = {
    def unsupported(what: String): Result[Pcm] =
      Left(STTError.UnsupportedFormat(s"Unsupported WAV format: $what", "wav", List("audio/wav")))
    if (fmt.channels <= 0) unsupported(s"${fmt.channels} channels")
    else if (fmt.rate <= 0) unsupported(s"sample rate ${fmt.rate}")
    else {
      val width = fmt.bits / 8
      val toSample16: Option[Int => Int] = (fmt.tag, fmt.bits) match {
        case (FormatPcm, 8)  => Some(i => ((bytes(i) & 0xff) - 128) << 8)
        case (FormatPcm, 16) => Some(i => (bytes(i) & 0xff) | (bytes(i + 1) << 8))
        case (FormatPcm, 24) => Some(i => (bytes(i + 1) & 0xff) | (bytes(i + 2) << 8))
        case (FormatPcm, 32) => Some(i => (bytes(i + 2) & 0xff) | (bytes(i + 3) << 8))
        case (FormatFloat, 32) =>
          Some { i =>
            val f = java.lang.Float.intBitsToFloat(le32(bytes, i).toInt)
            if (f.isNaN) 0 else math.round(math.max(-1f, math.min(1f, f)) * 32767f)
          }
        case _ => None
      }
      toSample16 match {
        case None => unsupported(s"format tag ${fmt.tag} at ${fmt.bits} bits (integer PCM or 32-bit float only)")
        case Some(sample) =>
          val frameSize = width * fmt.channels
          val samples   = (length / frameSize) * fmt.channels
          val out       = new Array[Byte](samples * 2)
          var s         = 0
          while (s < samples) {
            val v = sample(from + s * width)
            out(2 * s) = (v & 0xff).toByte
            out(2 * s + 1) = ((v >> 8) & 0xff).toByte
            s += 1
          }
          Right(Pcm(out, AudioMeta(fmt.rate, fmt.channels, 16)))
      }
    }
  }

  private def ascii(bytes: Array[Byte], offset: Int, length: Int): String =
    new String(bytes, offset, length, StandardCharsets.US_ASCII)

  private def le16(bytes: Array[Byte], at: Int): Int = (bytes(at) & 0xff) | ((bytes(at + 1) & 0xff) << 8)

  private def le32(bytes: Array[Byte], at: Int): Long =
    (bytes(at) & 0xffL) | ((bytes(at + 1) & 0xffL) << 8) | ((bytes(at + 2) & 0xffL) << 16) |
      ((bytes(at + 3) & 0xffL) << 24)
}
