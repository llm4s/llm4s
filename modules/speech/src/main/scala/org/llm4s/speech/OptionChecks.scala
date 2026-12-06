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

  /** The pitch shift accepted, in semitones: two octaves either way. */
  val MaxPitchSemitones: Double = 24.0

  /** The volume change accepted, in dB. */
  val MaxVolumeGainDb: Double = 40.0

  /**
   * The numeric options are finite and in range, for every backend alike: a NaN or infinite value is a
   * `ValidationError`, never sent nor turned into an exception. The speaking rate is a multiplier (1.0 is normal
   * speed), so it must be greater than 0; a backend may accept a narrower range.
   */
  def ttsValues(options: TTSOptions): Result[Unit] = {
    def check(name: String, value: Option[Double], max: Option[Double]): Option[ValidationError] =
      value.flatMap { v =>
        if (v.isNaN || v.isInfinite) Some(ValidationError(name, s"must be a finite number, got $v"))
        else max.filter(m => math.abs(v) > m).map(m => ValidationError(name, s"must be between -$m and $m, got $v"))
      }
    val rate = check("speakingRate", options.speakingRate, None).orElse(
      options.speakingRate
        .filter(_ <= 0.0)
        .map(v => ValidationError("speakingRate", s"must be greater than 0 (1.0 is normal speed), got $v"))
    )
    Seq(
      rate,
      check("pitchSemitones", options.pitchSemitones, Some(MaxPitchSemitones)),
      check("volumeGainDb", options.volumeGainDb, Some(MaxVolumeGainDb))
    ).flatten.headOption.toLeft(())
  }

  /** Refuses a non-finite or out-of-range value ([[ttsValues]]), then any option `backend` cannot apply. */
  def tts(
    options: TTSOptions,
    backend: String,
    language: Boolean,
    speakingRate: Boolean,
    pitch: Boolean,
    volume: Boolean
  ): Result[Unit] =
    ttsValues(options).flatMap(_ =>
      Seq(
        Option.when(options.language.isDefined && !language)("language"),
        Option.when(options.speakingRate.isDefined && !speakingRate)("speakingRate"),
        Option.when(options.pitchSemitones.isDefined && !pitch)("pitchSemitones"),
        Option.when(options.volumeGainDb.isDefined && !volume)("volumeGainDb")
      ).flatten.headOption.map(unsupported(_, backend)).toLeft(())
    )
}
