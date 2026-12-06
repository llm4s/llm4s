package org.llm4s.eval

import org.llm4s.annotation.Experimental
import org.llm4s.error.{ LLMError, ProcessingError }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.{ CompletionOptions, Conversation }
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import upickle.default.Writer

import scala.concurrent.duration.{ FiniteDuration, NANOSECONDS }

/**
 * What an evaluation runs on each case: a prompt on an `LLMClient`, a function, an agent or a RAG pipeline
 * (docs/design/llm4s-eval.md, "Targets"; the SPI of RFC 0013).
 *
 * An implementation keeps a fingerprint that changes when what it runs changes, and returns a failure as a `Left`: the
 * runner records it as the case's error, and the case counts as missing for every metric.
 *
 * @tparam I the case's input
 * @tparam O the output scorers read
 */
@Experimental
trait Target[-I, +O] {

  /** What the record pins about this target: name, version, model and options. */
  def fingerprint: TargetFingerprint

  /** The key an output cache stores this input's output under. */
  def cacheKey(input: I): String

  /** The sha-256 of the prompt this input renders to; `None` for a target whose prompt llm4s cannot see. */
  def promptHash(input: I): Option[String]

  /** Runs the target on one case. */
  def run(input: I, context: CaseContext): Result[TargetOutput[O]]
}

object Target {

  /**
   * A function as a target. Its prompt, if it has one, is invisible to llm4s, so `version` is the only thing that says
   * the function changed: bump it when it does.
   *
   * @param name    the target's name in the record
   * @param version the function's version
   * @param f       the function; a `Left` is the case's error
   */
  def fn[I: Writer, O](name: String, version: String)(f: I => Result[O]): Target[I, O] =
    new FnTarget[I, O](name, version, f)

  /**
   * A prompt as a target: one `complete` call per case, on the conversation `render` builds from the case's input. The
   * output is the reply's text; the completion is recorded in the case meter, a failed call as a call.
   *
   * @param name    the target's name in the record
   * @param version the prompt's version
   * @param client  the client to call; wrap it with [[Eval.meter]] for the run meter to see its calls
   * @param model   the model the client was built for, which an `LLMClient` does not expose; the record also lists the
   *                model each completion says answered
   * @param options the options of every call
   * @param render  the case's conversation
   */
  def prompt[I](name: String, version: String, client: LLMClient, model: ModelName, options: CompletionOptions)(
    render: I => Conversation
  ): Target[I, String] = new PromptTarget[I](name, version, client, model, options, render)

  private def elapsedSince(startedAt: Long): FiniteDuration =
    FiniteDuration(math.max(0L, System.nanoTime() - startedAt), NANOSECONDS)

  final private class FnTarget[I: Writer, O](name: String, version: String, f: I => Result[O]) extends Target[I, O] {
    val fingerprint: TargetFingerprint = TargetFingerprint(name, version)

    def cacheKey(input: I): String =
      Hashing.sha256Hex(
        ujson.Obj("kind" -> "fn", "name" -> name, "version" -> version, "input" -> CanonicalJson.writeJs(input))
      )

    def promptHash(input: I): Option[String] = None

    def run(input: I, context: CaseContext): Result[TargetOutput[O]] = {
      val startedAt = System.nanoTime()
      f(input).map(value => TargetOutput(value, elapsedSince(startedAt)))
    }
  }

  final private class PromptTarget[I](
    name: String,
    version: String,
    client: LLMClient,
    model: ModelName,
    options: CompletionOptions,
    render: I => Conversation
  ) extends Target[I, String] {
    private val optionsJson = Hashing.options(options)

    val fingerprint: TargetFingerprint = TargetFingerprint(name, version, Some(model), optionsJson)

    def cacheKey(input: I): String =
      Hashing.sha256Hex(
        ujson.Obj(
          "kind"    -> "prompt",
          "name"    -> name,
          "version" -> version,
          "model"   -> model.asString,
          "options" -> optionsJson,
          "prompt"  -> Hashing.prompt(render(input))
        )
      )

    def promptHash(input: I): Option[String] = Some(Hashing.prompt(render(input)))

    def run(input: I, context: CaseContext): Result[TargetOutput[String]] = {
      val conversation = render(input)
      val startedAt    = System.nanoTime()
      // a client that throws is a failed call too, recorded and returned as a Left, never the exception
      val result = scala.util
        .Try(client.complete(conversation, options))
        .toEither
        .left
        .map(e => ProcessingError("target", s"the client threw ${LLMError.describeCause(e)}", Some(e)))
        .flatten
      val latency = elapsedSince(startedAt)
      result.fold(_ => context.meter.recordFailedCall(), context.meter.record)
      result.map(completion => TargetOutput(completion.content, latency, Set(completion.model)))
    }
  }
}

/**
 * What a run record pins about a target. A changed fingerprint makes a run incomparable with a baseline's.
 *
 * @param name    the target's name
 * @param version its version, which the caller bumps when it changes
 * @param model   the model a prompt target was built for
 * @param options the options a prompt target sends, those set only (`{}` for none)
 */
@Experimental
final case class TargetFingerprint private (
  name: String,
  version: String,
  model: Option[ModelName],
  options: ujson.Value
) {
  def withName(name: String): TargetFingerprint              = copy(name = name)
  def withVersion(version: String): TargetFingerprint        = copy(version = version)
  def withModel(model: ModelName): TargetFingerprint         = copy(model = Some(model))
  def withModel(model: Option[ModelName]): TargetFingerprint = copy(model = model)
  def withOptions(options: ujson.Value): TargetFingerprint   = copy(options = options)
}

object TargetFingerprint {
  def apply(
    name: String,
    version: String,
    model: Option[ModelName] = None,
    options: ujson.Value = ujson.Obj()
  ): TargetFingerprint = new TargetFingerprint(name, version, model, options)
}

/**
 * One case's output.
 *
 * @param value   what the scorers read
 * @param latency how long the target took
 * @param models  the models that answered, as each completion reported it
 */
@Experimental
final case class TargetOutput[+O] private (value: O, latency: FiniteDuration, models: Set[ModelName]) {
  def withValue[O2](value: O2): TargetOutput[O2]            = TargetOutput(value, latency, models)
  def withLatency(latency: FiniteDuration): TargetOutput[O] = copy(latency = latency)
  def withModels(models: Set[ModelName]): TargetOutput[O]   = copy(models = models)
}

object TargetOutput {
  def apply[O](value: O, latency: FiniteDuration, models: Set[ModelName] = Set.empty): TargetOutput[O] =
    new TargetOutput(value, latency, models)
}
