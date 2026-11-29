package org.llm4s.speech

import org.llm4s.error.ValidationError
import org.llm4s.speech.stt.STTOptions
import org.llm4s.speech.tts.TTSOptions
import org.llm4s.types.Result

/**
 * The one place each backend states which options it honours (#3146): an option a backend cannot apply is a
 * `ValidationError` naming the option and the backend, never silently dropped. The guide's per-backend table
 * (`docs/guide/speech.md`, *Options by backend*) lists the same.
 */
private[speech] object OptionChecks {

  private def unsupported(option: String, backend: String): ValidationError =
    ValidationError(option, s"is not supported by $backend; leave it unset for this backend")

  /**
   * `options`, checked as `STTOptions.validate` checks them (a BCP 47 language, a threshold in [0, 1], a prompt of
   * at most 4000 characters), then refused for any option `backend` does not support. Diarization is supported by
   * no backend.
   */
  def stt(
    options: STTOptions,
    backend: String,
    timestamps: Boolean,
    prompt: Boolean,
    confidence: Boolean
  ): Result[STTOptions] =
    STTOptions
      .validate(
        options.language,
        options.prompt,
        options.enableTimestamps,
        options.diarization,
        options.confidenceThreshold
      )
      .flatMap { valid =>
        Seq(
          Option.when(valid.enableTimestamps && !timestamps)("enableTimestamps"),
          Option.when(valid.prompt.isDefined && !prompt)("prompt"),
          Option.when(valid.confidenceThreshold > 0.0 && !confidence)("confidenceThreshold"),
          Option.when(valid.diarization)("diarization")
        ).flatten.headOption.map(unsupported(_, backend)).toLeft(valid)
      }

  /** Refuses any option of `options` that `backend` cannot apply. */
  def tts(
    options: TTSOptions,
    backend: String,
    language: Boolean,
    speakingRate: Boolean,
    pitch: Boolean,
    volume: Boolean
  ): Result[Unit] =
    Seq(
      Option.when(options.language.isDefined && !language)("language"),
      Option.when(options.speakingRate.isDefined && !speakingRate)("speakingRate"),
      Option.when(options.pitchSemitones.isDefined && !pitch)("pitchSemitones"),
      Option.when(options.volumeGainDb.isDefined && !volume)("volumeGainDb")
    ).flatten.headOption.map(unsupported(_, backend)).toLeft(())
}
