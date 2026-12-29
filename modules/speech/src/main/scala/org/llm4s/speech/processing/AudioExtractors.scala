package org.llm4s.speech.processing

import org.llm4s.speech.{ AudioMeta, AudioInput }
import org.llm4s.types.Result
import org.llm4s.error.ProcessingError
import org.llm4s.speech.io.AudioDecoding
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.io.InputStream

/**
 * Advanced audio processing patterns with variance annotations.
 * Implements the extractor pattern suggested in PR review comments.
 */

/**
 * Covariant AudioProcessor - can process audio and produce results of type A or its supertypes.
 * Covariance allows substitution: AudioProcessor[String] can be used where AudioProcessor[Any] is expected.
 */
trait AudioProcessor[+A] {
  def process(input: AudioInput): Result[A]
  def name: String
}

/**
 * Contravariant AudioConsumer - can consume audio data of type A or its subtypes.
 * Contravariance allows substitution: AudioConsumer[Any] can be used where AudioConsumer[String] is expected.
 */
trait AudioConsumer[-A] {
  def consume(audio: A): Result[Unit]
  def name: String
}

/**
 * Audio input extractors for different sources
 */
object AudioInputExtractors {

  /**
   * Extract 16-bit PCM and its metadata from AudioInput, through the shared decoder (`AudioDecoding.decode`, #3143):
   * a WAV file's or WAV bytes' header is parsed, never assumed or returned as audio; other bytes and streams are raw
   * 16-bit PCM at their declared rate and channels. A file that is not WAV is a `Left`.
   */
  object BytesExtractor extends AudioProcessor[(Array[Byte], AudioMeta)] {
    def process(input: AudioInput): Result[(Array[Byte], AudioMeta)] =
      AudioDecoding.decode(input).map(pcm => (pcm.data, pcm.meta))

    def name: String = "bytes-extractor"
  }

  /**
   * Extract metadata only from AudioInput: read from a WAV file's or WAV bytes' header, else the declared rate and
   * channels at 16 bits. A stream is not read, so its declared format is reported.
   */
  object MetadataExtractor extends AudioProcessor[AudioMeta] {
    def process(input: AudioInput): Result[AudioMeta] = input match {
      case AudioInput.FileAudio(_) => AudioDecoding.decode(input).map(_.meta)
      case AudioInput.BytesAudio(bytes, sampleRate, numChannels) =>
        AudioDecoding.parseWav(bytes) match {
          case Some(parsed) => parsed.map(_.meta)
          case None         => Right(AudioMeta(sampleRate = sampleRate, numChannels = numChannels, bitDepth = 16))
        }
      case AudioInput.StreamAudio(_, sampleRate, numChannels) =>
        Right(AudioMeta(sampleRate = sampleRate, numChannels = numChannels, bitDepth = 16))
    }

    def name: String = "metadata-extractor"
  }

  /**
   * Extract file path from AudioInput (if available)
   */
  object PathExtractor extends AudioProcessor[Option[Path]] {
    def process(input: AudioInput): Result[Option[Path]] = input match {
      case AudioInput.FileAudio(path) => Right(Some(path))
      case _                          => Right(None)
    }

    def name: String = "path-extractor"
  }

  /**
   * Extract stream from AudioInput (if available)
   */
  object StreamExtractor extends AudioProcessor[Option[InputStream]] {
    def process(input: AudioInput): Result[Option[InputStream]] = input match {
      case AudioInput.StreamAudio(stream, _, _) => Right(Some(stream))
      case _                                    => Right(None)
    }

    def name: String = "stream-extractor"
  }
}

/**
 * Audio consumers for different output targets
 */
object AudioConsumers {

  /**
   * Consumer that writes audio to a file
   */
  case class FileConsumer(path: Path) extends AudioConsumer[(Array[Byte], AudioMeta)] {
    def consume(audio: (Array[Byte], AudioMeta)): Result[Unit] = {
      val (bytes, meta) = audio
      import org.llm4s.speech.io.WavFileGenerator
      import org.llm4s.speech.{ GeneratedAudio, AudioFormat }

      val generatedAudio = GeneratedAudio(bytes, meta, AudioFormat.WavPcm16)
      WavFileGenerator.saveAsWav(generatedAudio, path).map(_ => ())
    }

    def name: String = s"file-consumer($path)"
  }

  /**
   * Consumer that validates audio data
   */
  case class ValidationConsumer(validator: AudioValidator[(Array[Byte], AudioMeta)])
      extends AudioConsumer[(Array[Byte], AudioMeta)] {

    def consume(audio: (Array[Byte], AudioMeta)): Result[Unit] =
      validator.validate(audio).map(_ => ())

    def name: String = s"validation-consumer(${validator.getClass.getSimpleName})"
  }

  /**
   * Consumer that logs audio information
   */
  object LoggingConsumer extends AudioConsumer[Any] {
    private val logger = LoggerFactory.getLogger(getClass)

    def consume(audio: Any): Result[Unit] = {
      audio match {
        case (bytes: Array[Byte], meta: AudioMeta) =>
          logger.info(
            "Audio: {} bytes, {}Hz, {}ch, {}bit",
            bytes.length,
            meta.sampleRate,
            meta.numChannels,
            meta.bitDepth
          )
        case meta: AudioMeta =>
          logger.info("AudioMeta: {}Hz, {}ch, {}bit", meta.sampleRate, meta.numChannels, meta.bitDepth)
        case other =>
          logger.info("Audio data: {}", other.getClass.getSimpleName)
      }
      Right(())
    }

    def name: String = "logging-consumer"
  }

  /**
   * Consumer that does nothing (null object pattern)
   */
  object NoOpConsumer extends AudioConsumer[Any] {
    def consume(audio: Any): Result[Unit] = Right(())
    def name: String                      = "noop-consumer"
  }
}

/**
 * Composition utilities for processors and consumers
 */
object AudioProcessing {

  /**
   * Pipe processor output to consumer
   */
  def pipe[A](processor: AudioProcessor[A], consumer: AudioConsumer[A]): AudioInput => Result[Unit] =
    (input: AudioInput) =>
      for {
        result <- processor.process(input)
        _      <- consumer.consume(result)
      } yield ()

  /**
   * Chain multiple processors (covariant composition)
   */
  def chain[A, B](
    first: AudioProcessor[A],
    second: A => AudioProcessor[B]
  ): AudioProcessor[B] = new AudioProcessor[B] {
    def process(input: AudioInput): Result[B] =
      for {
        intermediate <- first.process(input)
        result       <- second(intermediate).process(input)
      } yield result

    def name: String = s"${first.name} -> chained"
  }

  /**
   * Broadcast to multiple consumers (contravariant fan-out)
   */
  def broadcast[A](consumers: AudioConsumer[A]*): AudioConsumer[A] = new AudioConsumer[A] {
    def consume(audio: A): Result[Unit] = {
      val results  = consumers.map(_.consume(audio))
      val failures = results.collect { case Left(error) => error }

      if (failures.nonEmpty) {
        Left(ProcessingError.audioValidation(s"Broadcast failed: ${failures.map(_.message).mkString(", ")}"))
      } else {
        Right(())
      }
    }

    def name: String = s"broadcast(${consumers.map(_.name).mkString(", ")})"
  }

  /**
   * Conditional processor based on predicate
   */
  def conditional[A](
    predicate: AudioInput => Boolean,
    ifTrue: AudioProcessor[A],
    ifFalse: AudioProcessor[A]
  ): AudioProcessor[A] = new AudioProcessor[A] {
    def process(input: AudioInput): Result[A] =
      if (predicate(input)) ifTrue.process(input) else ifFalse.process(input)

    def name: String = s"conditional(${ifTrue.name}, ${ifFalse.name})"
  }

  /**
   * Error recovery processor
   */
  def withFallback[A](
    primary: AudioProcessor[A],
    fallback: AudioProcessor[A]
  ): AudioProcessor[A] = new AudioProcessor[A] {
    def process(input: AudioInput): Result[A] =
      primary.process(input).orElse(fallback.process(input))

    def name: String = s"${primary.name} with fallback ${fallback.name}"
  }
}
