package org.llm4s.javaapi

import org.llm4s.llmconnect.model.{ CompletionOptions, ReasoningEffort, ServiceTier, Thinking }

import java.util.{ Objects, Optional, OptionalDouble, OptionalInt }

/**
 * The options of one completion request, built for Java and Kotlin callers and passed to
 * `JLlmClient.complete(Conversation, JCompletionOptions)`.
 *
 * {{{
 * JCompletionOptions options = JCompletionOptions.builder()
 *     .temperature(0.2)
 *     .maxTokens(512)
 *     .reasoning(JReasoningEffort.HIGH)
 *     .build();
 * LlmResult<String> answer = client.complete(conversation, options);
 * }}}
 *
 * A setting left unset is not sent, so the provider's default applies: no temperature, top-p, presence or frequency
 * penalty, token limit, reasoning level, thinking mode or service tier. Every setting is read as an `Optional`,
 * `OptionalInt` or `OptionalDouble`, and set either directly or with one, so an empty one clears it. No Scala type
 * appears in a signature.
 *
 * A value: two are equal when every setting is. Tools and response formats are not options here yet.
 */
final class JCompletionOptions private (token: FacadeToken, private[javaapi] val underlying: CompletionOptions) {

  FacadeToken.check(token, "JCompletionOptions")

  /** The sampling temperature: higher is more random; empty for the provider's default. Reasoning models may ignore it. */
  def temperature: OptionalDouble = JCompletionOptions.optionalDouble(underlying.temperature)

  /** Nucleus sampling: only tokens within this cumulative probability are considered; empty for the provider's default. */
  def topP: OptionalDouble = JCompletionOptions.optionalDouble(underlying.topP)

  /** The most tokens the completion may contain, or empty for the provider's default. */
  def maxTokens: OptionalInt = JCompletionOptions.optionalInt(underlying.maxTokens)

  /** The penalty for a token that has appeared at all, encouraging new topics; empty for the provider's default. */
  def presencePenalty: OptionalDouble = JCompletionOptions.optionalDouble(underlying.presencePenalty)

  /** The penalty for a token in proportion to how often it has appeared, discouraging repetition; empty for the provider's default. */
  def frequencyPenalty: OptionalDouble = JCompletionOptions.optionalDouble(underlying.frequencyPenalty)

  /** The reasoning level asked for, or empty for none. */
  def reasoning: Optional[JReasoningEffort] =
    underlying.reasoning.fold(Optional.empty[JReasoningEffort]())(e => Optional.of(JCompletionOptions.toJava(e)))

  /** The thinking mode asked for, or empty to leave it to [[reasoning]] and the provider. */
  def thinking: Optional[JThinking] =
    underlying.thinking.fold(Optional.empty[JThinking]())(t => Optional.of(JCompletionOptions.toJava(t)))

  /** The service tier asked for, or empty to leave it to the provider. */
  def serviceTier: Optional[JServiceTier] =
    underlying.serviceTier.collect(JCompletionOptions.toJavaTier).fold(Optional.empty[JServiceTier]())(Optional.of)

  /** The prompt cache configured, or empty if none. */
  def promptCache: Optional[JPromptCache] =
    underlying.promptCache.map(c => Optional.of(JPromptCache.from(c))).getOrElse(Optional.empty())

  /** A builder that starts from these options. */
  def toBuilder: JCompletionOptions.Builder = new JCompletionOptions.Builder(FacadeToken.INSTANCE, underlying)

  override def equals(other: Any): Boolean = other match {
    case that: JCompletionOptions => underlying == that.underlying
    case _                        => false
  }

  override def hashCode: Int = underlying.hashCode

  override def toString: String =
    s"JCompletionOptions(temperature=${text(temperature)}, topP=${text(topP)}, maxTokens=${text(maxTokens)}, " +
      s"presencePenalty=${text(presencePenalty)}, frequencyPenalty=${text(frequencyPenalty)}, " +
      s"reasoning=${reasoning.map[String](_.name).orElse("unset")}, thinking=${thinking.map[String](_.toString).orElse("unset")}, " +
      s"serviceTier=${serviceTier.map[String](_.name).orElse("unset")}, " +
      s"promptCache=${promptCache.map[String](_.toString).orElse("unset")})"

  private def text(value: OptionalInt): String =
    if (value.isPresent) value.getAsInt.toString else "unset"

  private def text(value: OptionalDouble): String =
    if (value.isPresent) value.getAsDouble.toString else "unset"
}

object JCompletionOptions {

  /** A builder holding core's defaults. */
  def builder(): Builder = new Builder(FacadeToken.INSTANCE, CompletionOptions())

  /**
   * Builds a [[JCompletionOptions]]. Immutable: every setter returns a new builder, so one may be shared and
   * extended in two ways. A value no provider accepts - a negative or non-finite temperature, a top-p outside
   * `0..1`, a non-finite penalty, a token count below 1 - throws `IllegalArgumentException` at once, and a
   * `null` throws `NullPointerException`; a range only some models accept is left to the provider.
   */
  final class Builder private[javaapi] (token: FacadeToken, options: CompletionOptions) {

    FacadeToken.check(token, "JCompletionOptions.Builder")

    /** Sets the sampling temperature; at least `0`. */
    def temperature(value: Double): Builder =
      next(options.withTemperature(check(value, value >= 0, "temperature", "at least 0")))

    /** Sets the sampling temperature, at least `0`, or clears it when the value is empty. */
    def temperature(value: OptionalDouble): Builder =
      next(options.withTemperature(optional(value, "temperature")(v => check(v, v >= 0, "temperature", "at least 0"))))

    /** Sets nucleus sampling; from `0` to `1`. */
    def topP(value: Double): Builder =
      next(options.withTopP(check(value, value >= 0 && value <= 1, "topP", "between 0 and 1")))

    /** Sets nucleus sampling, from `0` to `1`, or clears it when the value is empty. */
    def topP(value: OptionalDouble): Builder =
      next(options.withTopP(optional(value, "topP")(v => check(v, v >= 0 && v <= 1, "topP", "between 0 and 1"))))

    /** Limits the completion to `value` tokens; at least `1`. */
    def maxTokens(value: Int): Builder = next(options.withMaxTokens(positive(value, "maxTokens")))

    /** Limits the completion to the value's tokens, or clears the limit when it is empty. */
    def maxTokens(value: OptionalInt): Builder = next(options.withMaxTokens(positive(value, "maxTokens")))

    /** Sets the presence penalty; any finite value, the range being the provider's. */
    def presencePenalty(value: Double): Builder =
      next(options.withPresencePenalty(check(value, true, "presencePenalty", "finite")))

    /** Sets the presence penalty, any finite value, or clears it when the value is empty. */
    def presencePenalty(value: OptionalDouble): Builder =
      next(options.withPresencePenalty(optional(value, "presencePenalty")(check(_, true, "presencePenalty", "finite"))))

    /** Sets the frequency penalty; any finite value, the range being the provider's. */
    def frequencyPenalty(value: Double): Builder =
      next(options.withFrequencyPenalty(check(value, true, "frequencyPenalty", "finite")))

    /** Sets the frequency penalty, any finite value, or clears it when the value is empty. */
    def frequencyPenalty(value: OptionalDouble): Builder =
      next(
        options.withFrequencyPenalty(optional(value, "frequencyPenalty")(check(_, true, "frequencyPenalty", "finite")))
      )

    /** Asks for this level of reasoning. */
    def reasoning(effort: JReasoningEffort): Builder =
      next(options.withReasoning(toCore(Objects.requireNonNull(effort, "reasoning must not be null"))))

    /** Asks for the value's level of reasoning, or for none when it is empty. */
    def reasoning(effort: Optional[JReasoningEffort]): Builder =
      next(
        options.withReasoning(
          Option(Objects.requireNonNull(effort, "reasoning must not be null").orElse(null)).map(toCore)
        )
      )

    /**
     * Sets how the model thinks: [[JThinking.off]], [[JThinking.adaptive]] or a [[JThinking.budget]]. An explicit
     * thinking mode wins over [[reasoning]]; a provider that cannot send it as asked reports what it sent instead.
     */
    def thinking(value: JThinking): Builder =
      next(options.withThinking(Objects.requireNonNull(value, "thinking must not be null").underlying))

    /** Sets the value's thinking mode, or clears it when it is empty. */
    def thinking(value: Optional[JThinking]): Builder =
      next(
        options.withThinking(
          Option(Objects.requireNonNull(value, "thinking must not be null").orElse(null)).map(_.underlying)
        )
      )

    /**
     * Asks the provider to serve the request at this tier: [[JServiceTier.FLEX]] for a cheaper, slower answer,
     * [[JServiceTier.PRIORITY]] for a faster one. A provider that cannot send it as asked reports what it did.
     */
    def serviceTier(tier: JServiceTier): Builder =
      next(options.withServiceTier(toCore(Objects.requireNonNull(tier, "serviceTier must not be null"))))

    /** Asks for the value's service tier, or for none when it is empty. */
    def serviceTier(tier: Optional[JServiceTier]): Builder =
      next(
        options.withServiceTier(
          Option(Objects.requireNonNull(tier, "serviceTier must not be null").orElse(null)).map(toCore)
        )
      )

    /** Sets the prompt cache. */
    def promptCache(cache: JPromptCache): Builder =
      next(options.withPromptCache(Some(Objects.requireNonNull(cache, "promptCache must not be null").underlying)))

    /** Sets the prompt cache, or clears it when the value is empty. */
    def promptCache(cache: Optional[JPromptCache]): Builder =
      next(
        options.withPromptCache(
          Option(Objects.requireNonNull(cache, "promptCache must not be null").orElse(null)).map(_.underlying)
        )
      )

    /** The options set so far. */
    def build(): JCompletionOptions = new JCompletionOptions(FacadeToken.INSTANCE, options)

    private def next(updated: CompletionOptions): Builder = new Builder(FacadeToken.INSTANCE, updated)
  }

  private def check(value: Double, inRange: Boolean, name: String, rule: String): Double =
    if (value.isFinite && inRange) value
    else throw new IllegalArgumentException(s"$name must be $rule, got $value")

  private def positive(value: Int, name: String): Int =
    if (value >= 1) value else throw new IllegalArgumentException(s"$name must be at least 1, got $value")

  private def positive(value: OptionalInt, name: String): Option[Int] = {
    val present = Objects.requireNonNull(value, s"$name must not be null")
    if (present.isPresent) Some(positive(present.getAsInt, name)) else None
  }

  private def optional(value: OptionalDouble, name: String)(checked: Double => Double): Option[Double] = {
    val present = Objects.requireNonNull(value, s"$name must not be null")
    if (present.isPresent) Some(checked(present.getAsDouble)) else None
  }

  private def optionalInt(value: Option[Int]): OptionalInt = value.fold(OptionalInt.empty())(OptionalInt.of)

  private def optionalDouble(value: Option[Double]): OptionalDouble =
    value.fold(OptionalDouble.empty())(OptionalDouble.of)

  private def toCore(effort: JReasoningEffort): ReasoningEffort = effort match {
    case JReasoningEffort.MINIMAL => ReasoningEffort.Minimal
    case JReasoningEffort.LOW     => ReasoningEffort.Low
    case JReasoningEffort.MEDIUM  => ReasoningEffort.Medium
    case JReasoningEffort.HIGH    => ReasoningEffort.High
    case JReasoningEffort.XHIGH   => ReasoningEffort.XHigh
    case JReasoningEffort.MAX     => ReasoningEffort.Max
  }

  private def toCore(tier: JServiceTier): ServiceTier = tier match {
    case JServiceTier.AUTO     => ServiceTier.Auto
    case JServiceTier.DEFAULT  => ServiceTier.Default
    case JServiceTier.FLEX     => ServiceTier.Flex
    case JServiceTier.PRIORITY => ServiceTier.Priority
    case JServiceTier.FAST     => ServiceTier.Fast
  }

  /** Every tier but `ServiceTier.Other`, which the builder cannot set. */
  private val toJavaTier: PartialFunction[ServiceTier, JServiceTier] = {
    case ServiceTier.Auto     => JServiceTier.AUTO
    case ServiceTier.Default  => JServiceTier.DEFAULT
    case ServiceTier.Flex     => JServiceTier.FLEX
    case ServiceTier.Priority => JServiceTier.PRIORITY
    case ServiceTier.Fast     => JServiceTier.FAST
  }

  private def toJava(thinking: Thinking): JThinking = thinking match {
    case Thinking.Off            => JThinking.off()
    case Thinking.Adaptive       => JThinking.adaptive()
    case Thinking.Budget(tokens) => JThinking.budget(tokens)
  }

  private def toJava(effort: ReasoningEffort): JReasoningEffort = effort match {
    case ReasoningEffort.Minimal => JReasoningEffort.MINIMAL
    case ReasoningEffort.Low     => JReasoningEffort.LOW
    case ReasoningEffort.Medium  => JReasoningEffort.MEDIUM
    case ReasoningEffort.High    => JReasoningEffort.HIGH
    case ReasoningEffort.XHigh   => JReasoningEffort.XHIGH
    case ReasoningEffort.Max     => JReasoningEffort.MAX
  }
}
