// scalafix:off DisableSyntax.NoPureConfigDefault
package org.llm4s.configpolicy

import org.llm4s.config.Llm4sConfig
import pureconfig.ConfigSource

import java.util.Locale
import scala.annotation.tailrec

object CheckPolicies {
  private val Usage = "Usage: [--env=<name>] [--config=<file>] (or --env <name> --config <file>)"

  final private[configpolicy] case class CliArgs(
    envName: String = "prod",
    configFile: Option[String] = None
  )

  def main(args: Array[String]): Unit = sys.exit(run(args))

  /**
   * Checks the config `args` name (`--env <name>`, `--env=<name>`, `--config <file>`, `--config=<file>`) and returns
   * the exit code: `0` when it passes the environment's policy, `1` when it violates it or does not load, `2` for
   * invalid arguments or an unknown `--env`.
   */
  def run(args: Array[String]): Int =
    parseArgs(args) match {
      case Left(error) =>
        Console.err.println(error)
        2
      case Right(cliArgs) =>
        resolveEnv(cliArgs.envName) match {
          case Left(error) =>
            Console.err.println(error)
            2
          case Right((environment, policy)) =>
            val source = sourceFor(cliArgs.configFile)

            val checked = for {
              providerConfig <- Llm4sConfig.providerFrom(source)
              keySources     <- Llm4sConfig.apiKeySourcesFrom(source)
            } yield ConfigPolicyEngine.check(providerConfig, policy, environment) ++
              ConfigPolicyEngine.checkApiKeySources(keySources, policy, environment)

            checked match {
              case Right(violations) =>
                if (violations.isEmpty) {
                  println(s"Config policy check passed for env=${cliArgs.envName}")
                  0
                } else {
                  Console.err.println(s"Config policy check failed for env=${cliArgs.envName}")
                  violations.foreach(v => Console.err.println(s" - [${v.rule}] ${v.message}"))
                  1
                }
              case Left(error) =>
                Console.err.println(s"Failed to load provider config: ${error.formatted}")
                1
            }
        }
    }

  private[configpolicy] def resolveEnv(
    envName: String
  ): Either[String, (CatalogEnvironment, ConfigPolicy)] =
    envName.toLowerCase(Locale.ROOT) match {
      case "dev" | "dev-sandbox" => Right((CatalogEnvironment.Dev, ConfigPolicy.devSandbox))
      case "staging"             => Right((CatalogEnvironment.Staging, ConfigPolicy.prodSafeDefaults))
      case "prod" | "prod-safe"  => Right((CatalogEnvironment.Prod, ConfigPolicy.prodSafeDefaults))
      case "permissive" | "none" => Right((CatalogEnvironment.Prod, ConfigPolicy.permissive))
      case _ =>
        Left(
          s"Unknown --env '$envName'. Use one of: dev, dev-sandbox, staging, prod, prod-safe, permissive, none"
        )
    }

  /**
   * The config to check. Without `--config`, the application's own: `ConfigSource.default`.
   *
   * With `--config <file>`, that file in place of `application.conf`, layered as normal loading
   * layers it: `-D` system properties over the file over every module's `reference.conf`. The
   * references matter: they are where provider modules bind their vendor's variable to
   * `llm4s.credentials.<id>.apiKey`, so without them a section relying on `OPENAI_API_KEY`
   * would be reported as missing its key, though the application would load it.
   */
  private[configpolicy] def sourceFor(configFile: Option[String]): ConfigSource =
    configFile.fold[ConfigSource](ConfigSource.default) { path =>
      ConfigSource.defaultOverrides
        .withFallback(ConfigSource.file(path))
        .withFallback(ConfigSource.defaultReference)
    }

  private def parseValue(flag: String, raw: String): Either[String, String] = {
    val trimmed = raw.trim
    if (trimmed.isEmpty) Left(s"Missing value for $flag. $Usage")
    else if (trimmed.startsWith("--")) Left(s"Invalid value '$trimmed' for $flag. $Usage")
    else Right(trimmed)
  }

  private[configpolicy] def parseArgs(args: Array[String]): Either[String, CliArgs] = {
    @tailrec
    def loop(i: Int, acc: CliArgs): Either[String, CliArgs] =
      if (i >= args.length) Right(acc)
      else
        args(i) match {
          case "--env" =>
            if (i + 1 < args.length)
              parseValue("--env", args(i + 1)) match {
                case Left(error)  => Left(error)
                case Right(value) => loop(i + 2, acc.copy(envName = value))
              }
            else Left(s"Missing value for --env. $Usage")
          case arg if arg.startsWith("--env=") =>
            parseValue("--env", arg.stripPrefix("--env=")) match {
              case Left(error)  => Left(error)
              case Right(value) => loop(i + 1, acc.copy(envName = value))
            }
          case "--config" =>
            if (i + 1 < args.length)
              parseValue("--config", args(i + 1)) match {
                case Left(error)  => Left(error)
                case Right(value) => loop(i + 2, acc.copy(configFile = Some(value)))
              }
            else Left(s"Missing value for --config. $Usage")
          case arg if arg.startsWith("--config=") =>
            parseValue("--config", arg.stripPrefix("--config=")) match {
              case Left(error)  => Left(error)
              case Right(value) => loop(i + 1, acc.copy(configFile = Some(value)))
            }
          case unknown =>
            Left(s"Unknown argument '$unknown'. $Usage")
        }

    loop(0, CliArgs())
  }
}
