package org.llm4s.configpolicy

import org.llm4s.config.OpenAICompatibleConfigKeys
import org.llm4s.llmconnect.config.OpenAICompatibleConfig

import java.util.Locale
import scala.annotation.tailrec

/**
 * Environment-variable-based config-policy CLI.
 *
 * Alternative facet to the catalog/HOCON [[CheckPolicies]] entry point.
 * Reads `LLM_*` environment variables, evaluates them against a named preset
 * ([[DefaultPolicies]]) and reports Pass/Warn/Skip/Fail.
 *
 * Usage: `--env=<name> --preset=<preset> [--verbose]` (or `--env <name> --preset <preset>`).
 *
 * Exit codes: `0` when every evaluated policy passes, `1` when any policy fails, and `2` when the
 * command line cannot be parsed, the preset is unknown, or every policy in it is skipped for the
 * chosen env, so nothing was checked.
 *
 * `LLM_MAX_TOKENS` and `LLM_REASONING_BUDGET` must be whole numbers from 0 to `Int.MaxValue` when
 * they are set. A value that is set but unreadable (`8k`, `-1`, a number too big for an `Int`) fails
 * the check with exit code `1` before any policy runs, instead of being read as not set.
 */
object EnvCheckPolicies {
  final case class Options(
    env: String = "prod",
    preset: String = "prod-safe",
    verbose: Boolean = false
  )

  private val Usage = "Usage: --env=<name> --preset=<preset> [--verbose] (or --env <name> --preset <preset>)"

  private def parseValue(flag: String, raw: String): Either[String, String] = {
    val trimmed = raw.trim
    if (trimmed.isEmpty) Left(s"Missing value for $flag. $Usage")
    else if (trimmed.startsWith("--")) Left(s"Invalid value '$trimmed' for $flag. $Usage")
    else Right(trimmed.toLowerCase(Locale.ROOT))
  }

  def parseArgs(args: Array[String]): Either[String, Options] = {
    @tailrec
    def loop(i: Int, acc: Options): Either[String, Options] =
      if (i >= args.length) Right(acc)
      else
        args(i) match {
          case "--env" =>
            if (i + 1 < args.length)
              parseValue("--env", args(i + 1)) match {
                case Left(error)  => Left(error)
                case Right(value) => loop(i + 2, acc.copy(env = value))
              }
            else Left(s"Missing value for --env. $Usage")
          case arg if arg.startsWith("--env=") =>
            parseValue("--env", arg.stripPrefix("--env=")) match {
              case Left(error)  => Left(error)
              case Right(value) => loop(i + 1, acc.copy(env = value))
            }
          case "--preset" =>
            if (i + 1 < args.length)
              parseValue("--preset", args(i + 1)) match {
                case Left(error)  => Left(error)
                case Right(value) => loop(i + 2, acc.copy(preset = value))
              }
            else Left(s"Missing value for --preset. $Usage")
          case arg if arg.startsWith("--preset=") =>
            parseValue("--preset", arg.stripPrefix("--preset=")) match {
              case Left(error)  => Left(error)
              case Right(value) => loop(i + 1, acc.copy(preset = value))
            }
          case "--verbose" =>
            loop(i + 1, acc.copy(verbose = true))
          case unknown =>
            Left(s"Unknown argument '$unknown'. $Usage")
        }

    loop(0, Options())
  }

  /**
   * Reads a [[ConfigSnapshot]] through `getEnv`.
   *
   * The base URL is `OPENAI_BASE_URL`, except for the generic `openai-compatible` provider -
   * named by `LLM_PROVIDER` or by an `LLM_MODEL=openai-compatible/<model>` prefix - whose
   * endpoint is `OPENAI_COMPATIBLE_BASE_URL`.
   */
  def snapshotFromEnv(getEnv: String => Option[String]): ConfigSnapshot = {
    val provider = getEnv("LLM_PROVIDER").map(_.toLowerCase(Locale.ROOT))
    val model    = getEnv("LLM_MODEL")
    val generic  = s"${OpenAICompatibleConfig.ProviderIdName}/"
    val genericEndpoint =
      provider.contains(OpenAICompatibleConfig.ProviderIdName) ||
        model.exists(_.trim.toLowerCase(Locale.ROOT).startsWith(generic))
    ConfigSnapshot(
      provider = provider,
      model = model,
      maxTokens = getEnv("LLM_MAX_TOKENS").flatMap(PolicyBuilder.parseInt),
      reasoningBudget = getEnv("LLM_REASONING_BUDGET").flatMap(PolicyBuilder.parseInt),
      region = getEnv("LLM_REGION").orElse(getEnv("AZURE_REGION")),
      baseUrl =
        if genericEndpoint then getEnv(OpenAICompatibleConfigKeys.OPENAI_COMPATIBLE_BASE_URL)
        else getEnv("OPENAI_BASE_URL")
    )
  }

  /** The numeric limits [[snapshotFromEnv]] reads. */
  private[configpolicy] val NumericVariables: List[String] = List("LLM_MAX_TOKENS", "LLM_REASONING_BUDGET")

  /**
   * One message for each of [[NumericVariables]] that is set and not blank but is not a whole
   * number from 0 to `Int.MaxValue`. [[snapshotFromEnv]] reads such a value as not set, so without
   * this check a typo would skip the limit it was meant to enforce.
   */
  private[configpolicy] def unreadableNumbers(getEnv: String => Option[String]): List[String] =
    NumericVariables.flatMap { key =>
      getEnv(key).filter(_.trim.nonEmpty).collect {
        case raw if !PolicyBuilder.parseInt(raw).exists(_ >= 0) =>
          s"$key is '$raw': expected a whole number from 0 to ${Int.MaxValue}"
      }
    }

  // Note: This CLI tool deliberately reads raw env vars for pre-config validation
  // (before Llm4sConfig is available), which is acceptable for a standalone entry point.
  // scalafix:off DisableSyntax.NoSysEnv
  def run(options: Options, getEnv: String => Option[String] = key => sys.env.get(key)): Int =
    // scalafix:on DisableSyntax.NoSysEnv
    (DefaultPolicies.getPreset(options.preset), unreadableNumbers(getEnv)) match {
      case (None, _) =>
        println(s"Unknown preset '${options.preset}'. Available presets: ${DefaultPolicies.listPresets.mkString(", ")}")
        2
      case (Some(_), unreadable) if unreadable.nonEmpty =>
        unreadable.foreach(println)
        1
      case (Some(policies), _) =>
        val snapshot = snapshotFromEnv(getEnv)
        val result   = ConfigPolicyRunner.evaluate(snapshot, options.env, policies)
        println(ConfigPolicyRunner.formatReport(result, options.verbose))
        val nothingChecked = result.results.nonEmpty && result.skipped.size == result.results.size
        if (nothingChecked) {
          println(s"No policy in preset '${options.preset}' applies to env '${options.env}'; nothing was checked.")
          2
        } else if (result.passed) 0
        else 1
    }

  def main(args: Array[String]): Unit =
    parseArgs(args) match {
      case Left(error) =>
        Console.err.println(error)
        sys.exit(2)
      case Right(options) =>
        sys.exit(run(options))
    }
}
