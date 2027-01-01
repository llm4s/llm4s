package org.llm4s.config

import cats.data.{ EitherNec, NonEmptyChain }
import cats.syntax.all._
import com.typesafe.config.{ Config, ConfigList, ConfigObject, ConfigUtil, ConfigValue, ConfigValueType }
import org.llm4s.error.ConfigurationError
import org.llm4s.llmconnect.auth.ApiKeyProvider
import org.llm4s.mcp.{
  MCPHttpOptions,
  MCPServerConfig,
  MCPTransport,
  SSETransport,
  StdioTransport,
  StreamableHTTPTransport,
  ToolChangePolicy
}
import org.llm4s.types.ProviderModelTypes.ApiKey
import org.llm4s.types.Result

import java.net.URI
import java.nio.file.{ Path => FilePath }
import java.util.Locale
import scala.concurrent.duration.FiniteDuration
import scala.jdk.CollectionConverters._
import scala.jdk.DurationConverters._
import scala.util.Try

/**
 * Reads the MCP servers an application declares under `llm4s.mcp.servers`, one section per server, named by its key:
 *
 * {{{
 * llm4s.mcp.servers {
 *   playwright { transport = "stdio", command = ["npx", "@playwright/mcp@0.0.86"], timeout = 60s }
 *   search {
 *     transport  = "streamable-http"
 *     url        = "https://mcp.example.com/mcp"
 *     apiKeyFile = "/run/secrets/search-mcp-key"
 *   }
 * }
 * }}}
 *
 * Each section becomes the [[org.llm4s.mcp.MCPServerConfig]] that `MCPServerConfig.stdio`, `.streamableHTTP` or `.sse`
 * builds from the same values. `transport` is `stdio`, `streamable-http` or `sse`. A `stdio` section reads `command`
 * (a list, required), `env`, `workingDirectory` and `inheritEnvironment`; an HTTP one reads `url` (required),
 * `headers`, and `apiKey` or `apiKeyFile`, sent as `Authorization: Bearer`. Every section reads `timeout` (a positive
 * duration, 30 seconds by default), `trustAnnotations`, `onToolChange` (`report` or `refuse`), `toolPrefix` and
 * `resourceTool`, which needs a `toolPrefix`.
 *
 * Each section is checked on its own and refused with a `ConfigurationError` naming the section and each field at
 * fault: a key the section does not read, a key of another transport, a missing or empty required field, a value of
 * the wrong type. `apiKeyFile` is read at load, so a missing file fails here rather than at the first request, and
 * again whenever the file changes. No value of `apiKey`, `headers` or `env` is put in an error, and a loaded config's
 * `toString` shows none of them. `llm4s-mcp`'s `reference.conf` declares the block empty.
 *
 * The `Config` is loaded as `Llm4sConfig.from` loads it, as Typesafe Config's `load(config)` does: system properties
 * override it, every `reference.conf` sits under it, and its `${?VAR}` substitutions are resolved against the process
 * environment. Pass the application's own, as Typesafe Config loads it or a framework hands it over, or one just
 * parsed; one that cannot be resolved fails with a `ConfigurationError`.
 */
object MCPServersConfigLoader {

  /** Where the server sections live. */
  val Path: String = "llm4s.mcp.servers"

  /** The longest a value from the config (an unknown transport, an unknown key) is quoted in an error. */
  private val MaxQuoted = 64

  /** The most sections an error lists or reports, so its length does not grow with the config. */
  private val MaxListed = 20

  private val CommonKeys =
    Vector("transport", "timeout", "trustAnnotations", "onToolChange", "toolPrefix", "resourceTool", "maxResultChars")
  private val StdioKeys = Vector("command", "env", "workingDirectory", "inheritEnvironment")
  private val HttpKeys  = Vector("url", "headers", "apiKey", "apiKeyFile")

  private enum Kind(val label: String) {
    case Stdio          extends Kind("stdio")
    case StreamableHttp extends Kind("streamable-http")
    case Sse            extends Kind("sse")
  }

  /** One field's fault: the full path of the field and the sentence that says what is wrong with it. */
  final private case class Problem(path: String, message: String)

  private type Checked[A] = EitherNec[Problem, A]

  /**
   * Every server under `llm4s.mcp.servers`, in name order: the order an `MCPToolRegistry` looks a tool name up in.
   *
   * @return the servers (none when the block is absent or empty), or one `ConfigurationError` naming each invalid
   *         section and its fields
   */
  def load(config: Config): Result[Seq[MCPServerConfig]] =
    resolvedSections(config).flatMap { found =>
      val loaded  = found.map { case (name, value) => section(name, value) }
      val invalid = loaded.collect { case Left(e) => e }
      if (invalid.isEmpty) Right(loaded.collect { case Right(server) => server })
      else {
        val shown = invalid.take(MaxListed).map(_.message)
        val more  = if (invalid.size > MaxListed) s"; and ${invalid.size - MaxListed} more" else ""
        Left(
          ConfigurationError(
            s"${invalid.size} of ${loaded.size} MCP servers under $Path are invalid: ${shown.mkString("; ")}$more",
            invalid.flatMap(_.missingKeys)
          )
        )
      }
    }

  /**
   * The server in section `name` of `llm4s.mcp.servers`, checked on its own: another section's fault does not stop it.
   *
   * @return the server, or a `ConfigurationError` naming its fields at fault, or the configured names when there is
   *         no such section
   */
  def load(config: Config, name: String): Result[MCPServerConfig] =
    resolvedSections(config).flatMap { found =>
      found.find(_._1 == name) match {
        case Some((_, value)) => section(name, value)
        case None =>
          val names = found.map(_._1)
          val listed =
            if (names.isEmpty) "none is configured"
            else {
              val more = if (names.size > MaxListed) s" and ${names.size - MaxListed} more" else ""
              s"the configured ones are ${names.take(MaxListed).map(quoted).mkString(", ")}$more"
            }
          Left(ConfigurationError(s"No MCP server ${sectionPath(name)}: $listed", Seq(sectionPath(name))))
      }
    }

  /** The sections of `config` loaded as `Llm4sConfig.from` loads it: `-D` properties over it, `${?VAR}` resolved. */
  private def resolvedSections(config: Config): Result[Vector[(String, ConfigValue)]] =
    Llm4sConfig.loaded(config).flatMap(sections)

  /** The sections of `llm4s.mcp.servers` by name, sorted, without those set to `null`. */
  private def sections(config: Config): Result[Vector[(String, ConfigValue)]] =
    Try {
      if (!config.hasPath(Path)) Right(Vector.empty)
      else
        config.getValue(Path) match {
          // a section set to null is removed, as HOCON removes what a lower layer declares
          case block: ConfigObject =>
            Right(block.asScala.toVector.filterNot(_._2.valueType == ConfigValueType.NULL).sortBy(_._1))
          case other =>
            Left(
              ConfigurationError(
                s"$Path must be an object of server sections, not ${typeName(other.valueType)}",
                Seq(Path)
              )
            )
        }
    }.toEither.left.map(unreadable(Path, _)).flatten

  private def section(name: String, value: ConfigValue): Either[ConfigurationError, MCPServerConfig] = {
    val at = sectionPath(name)
    value match {
      case obj: ConfigObject =>
        Try(server(name, at, obj)).toEither.left
          .map(e => NonEmptyChain.one(Problem(at, unreadable(at, e).message)))
          .flatten
          .left
          .map { problems =>
            val list = problems.toChain.toVector
            ConfigurationError(list.map(_.message).mkString("; "), list.map(_.path).distinct)
          }
      case other =>
        Left(ConfigurationError(s"$at must be an object (a server section), not ${typeName(other.valueType)}", Seq(at)))
    }
  }

  private def server(name: String, at: String, obj: ConfigObject): Checked[MCPServerConfig] = {
    val fields = new Fields(at, obj)
    val common = (
      fields.timeout,
      fields.boolean("trustAnnotations", default = false),
      fields.onToolChange,
      fields.optionalString("toolPrefix"),
      fields.resourceTool,
      fields.maxResultChars
    ).parTupled

    fields.kind match {
      case Left(problem) =>
        // Without a transport the other keys cannot be judged; the common fields still can.
        Left(common.fold(more => problem +: more, _ => NonEmptyChain.one(problem)))
      case Right(kind) =>
        val keys = fields.keysFor(kind)
        val transport: Checked[MCPTransport] = kind match {
          case Kind.Stdio =>
            (
              fields.command,
              fields.stringMap("env"),
              fields.workingDirectory,
              fields.boolean("inheritEnvironment", default = false)
            ).parMapN((command, env, dir, inherit) => StdioTransport(command, name, env, dir, inherit))
          case Kind.StreamableHttp | Kind.Sse =>
            (fields.url, fields.stringMap("headers"), fields.apiKey).parMapN { (url, headers, apiKey) =>
              val http = MCPHttpOptions(headers = headers, apiKey = apiKey)
              if (kind == Kind.Sse) SSETransport(url, name, http) else StreamableHTTPTransport(url, name, http)
            }
        }
        (keys, transport, common).parMapN { (_, t, c) =>
          MCPServerConfig(
            name,
            t,
            timeout = c._1,
            trustAnnotations = c._2,
            onToolChange = c._3,
            toolPrefix = c._4,
            resourceTool = c._5,
            maxResultChars = c._6
          )
        }
    }
  }

  /** The fields of one section, each read into a value or the [[Problem]] that says why it cannot be. */
  final private class Fields(at: String, obj: ConfigObject) {

    private def path(key: String): String = s"$at.$key"

    private def problem(key: String, message: String): Checked[Nothing] =
      Left(NonEmptyChain.one(Problem(path(key), s"${path(key)} $message")))

    private def value(key: String): Option[ConfigValue] =
      Option(obj.get(key)).filterNot(_.valueType == ConfigValueType.NULL)

    /**
     * A string, number or boolean as the text written: `getString` keeps an unquoted `0123` or `1.10` as written, where
     * the parsed number would print `123` or `1.1`.
     */
    private def text(v: ConfigValue): Option[String] = v.valueType match {
      case ConfigValueType.STRING | ConfigValueType.NUMBER | ConfigValueType.BOOLEAN =>
        Some(v.atKey("v").getString("v"))
      case _ => None
    }

    private def string(key: String): Checked[Option[String]] =
      value(key) match {
        case None => Right(None)
        case Some(v) =>
          text(v).fold[Checked[Option[String]]](problem(key, s"must be a string, not ${typeName(v.valueType)}"))(s =>
            Right(Some(s))
          )
      }

    def optionalString(key: String): Checked[Option[String]] =
      string(key).map(_.filter(_.trim.nonEmpty))

    def kind: Either[Problem, Kind] = {
      val choices                = Kind.values.map(_.label).mkString(", ")
      def fault(message: String) = Left(Problem(path("transport"), s"${path("transport")} $message"))
      value("transport") match {
        case None => fault(s"is missing: set it to one of $choices")
        case Some(v) =>
          text(v) match {
            case None => fault(s"must be one of $choices, not ${typeName(v.valueType)}")
            case Some(raw) =>
              Kind.values
                .find(_.label == raw.trim.toLowerCase(Locale.ROOT))
                .toRight(
                  Problem(path("transport"), s"${path("transport")} is ${quoted(raw)}; expected one of $choices")
                )
          }
      }
    }

    /** Refuses a key the section does not read: one of another transport, or one no section reads. */
    def keysFor(kind: Kind): Checked[Unit] = {
      val own   = CommonKeys ++ (if (kind == Kind.Stdio) StdioKeys else HttpKeys)
      val other = if (kind == Kind.Stdio) HttpKeys else StdioKeys
      val reads = s"a ${kind.label} server reads ${own.mkString(", ")}"
      // a key set to null is unset, as value() reads it, so it is never refused
      val set = obj.asScala.collect { case (k, v) if v.valueType != ConfigValueType.NULL => k }.toVector
      val problems = set.sorted.filterNot(own.contains).map { key =>
        val shown = s"$at.${cut(key)}"
        if (other.contains(key)) Problem(path(key), s"$shown does not apply to a ${kind.label} server ($reads)")
        else {
          val nearest = own.minBy(k => distance(key.toLowerCase(Locale.ROOT), k.toLowerCase(Locale.ROOT)))
          Problem(path(key), s"$shown is not a setting of an MCP server; did you mean $nearest? ($reads)")
        }
      }
      NonEmptyChain.fromSeq(problems).toLeft(())
    }

    def timeout: Checked[FiniteDuration] =
      value("timeout") match {
        case None => Right(MCPServersConfigLoader.DefaultTimeout)
        case Some(_) =>
          Try(obj.toConfig.getDuration("timeout")).toOption match {
            case None => problem("timeout", "is not a duration: write one such as 30s or 2 minutes")
            case Some(d) if d.isNegative || d.isZero =>
              problem("timeout", "must be a positive duration, such as 30s")
            case Some(d) =>
              Try(d.toScala).toOption.fold[Checked[FiniteDuration]](problem("timeout", "is too long"))(Right(_))
          }
      }

    def boolean(key: String, default: Boolean): Checked[Boolean] =
      value(key) match {
        case None => Right(default)
        case Some(_) =>
          Try(obj.toConfig.getBoolean(key)).toOption.fold[Checked[Boolean]](problem(key, "must be true or false"))(
            Right(_)
          )
      }

    /** Its tool is named after the prefix, without which two servers' would have one name (#4224). */
    def resourceTool: Checked[Boolean] =
      boolean("resourceTool", default = false).flatMap { on =>
        if (on && optionalString("toolPrefix") == Right(None))
          problem("resourceTool", "needs a toolPrefix: its tool is offered as read_resource after the prefix")
        else Right(on)
      }

    def maxResultChars: Checked[Int] =
      value("maxResultChars") match {
        case None    => Right(MCPServerConfig.DefaultMaxResultChars)
        case Some(v) =>
          // from the text written: `getInt` reads 1.5 as 1
          text(v)
            .flatMap(_.trim.toIntOption)
            .filter(_ > 0)
            .fold[Checked[Int]](problem("maxResultChars", s"must be a whole number from 1 to ${Int.MaxValue}"))(
              Right(_)
            )
      }

    def onToolChange: Checked[ToolChangePolicy] =
      string("onToolChange").flatMap {
        case None => Right(ToolChangePolicy.Report)
        case Some(raw) =>
          raw.trim.toLowerCase(Locale.ROOT) match {
            case "report" => Right(ToolChangePolicy.Report)
            case "refuse" => Right(ToolChangePolicy.Refuse)
            case _        => problem("onToolChange", s"is ${quoted(raw)}; expected report or refuse")
          }
      }

    def command: Checked[Seq[String]] = {
      val example = """such as ["npx", "@playwright/mcp@0.0.86"]"""
      value("command") match {
        case None => problem("command", s"is missing: a stdio server needs the command line that starts it, $example")
        case Some(list: ConfigList) =>
          val parts = list.asScala.toVector.map(text)
          if (parts.exists(_.isEmpty)) problem("command", s"must be a list of strings, $example")
          else {
            val command = parts.flatten
            if (command.headOption.forall(_.trim.isEmpty))
              problem("command", s"must name the program to run first, $example")
            else Right(command)
          }
        case Some(v) => problem("command", s"must be a list, $example, not ${typeName(v.valueType)}")
      }
    }

    /**
     * An object of names to text values, without the names set to `null`; a value is never quoted in an error, since
     * it may be a credential.
     */
    def stringMap(key: String): Checked[Map[String, String]] =
      value(key) match {
        case None => Right(Map.empty)
        case Some(block: ConfigObject) =>
          block.asScala.toVector
            .filterNot(_._2.valueType == ConfigValueType.NULL)
            .sortBy(_._1)
            .traverse { case (name, v) =>
              text(v)
                .toRight(
                  NonEmptyChain.one(
                    Problem(path(key), s"${path(key)}.${quoted(name)} must be a string, not ${typeName(v.valueType)}")
                  )
                )
                .map(name -> _)
            }
            .map(_.toMap)
        case Some(v) => problem(key, s"must be an object of names to values, not ${typeName(v.valueType)}")
      }

    def workingDirectory: Checked[Option[FilePath]] =
      optionalString("workingDirectory").flatMap {
        case None => Right(None)
        case Some(raw) =>
          Try(FilePath.of(raw.trim)).toOption
            .fold[Checked[Option[FilePath]]](problem("workingDirectory", "is not a valid path on this platform"))(p =>
              Right(Some(p))
            )
      }

    /** The endpoint; never quoted in an error, since a URL may carry a credential. */
    def url: Checked[String] =
      optionalString("url").flatMap {
        case None => problem("url", "is missing: an HTTP server needs the URL of its endpoint")
        case Some(raw) =>
          val url = raw.trim
          val ok = Try(new URI(url)).toOption.exists { uri =>
            Option(uri.getScheme).exists(s => s.equalsIgnoreCase("http") || s.equalsIgnoreCase("https")) &&
            Option(uri.getHost).exists(_.nonEmpty)
          }
          if (ok) Right(url) else problem("url", "must be an http or https URL with a host")
      }

    /** `apiKey` or `apiKeyFile`, at most one; a key file is read now, so a missing one fails the load. */
    def apiKey: Checked[Option[ApiKeyProvider]] =
      (string("apiKey"), string("apiKeyFile")).parTupled.flatMap { case (key, file) =>
        (key.map(ApiKeyProvider.keyText).filter(_.nonEmpty), file.map(_.trim).filter(_.nonEmpty)) match {
          case (Some(_), Some(_)) =>
            Left(
              NonEmptyChain.one(
                Problem(
                  path("apiKeyFile"),
                  s"$at sets both apiKey and apiKeyFile; a server reads its key one way: remove one"
                )
              )
            )
          case (Some(k), None) =>
            ApiKeyProvider.keyFault(k) match {
              case Some(reason) => problem("apiKey", reason)
              case None         => Right(Some(ApiKeyProvider.static(ApiKey(k))))
            }
          case (None, Some(f)) =>
            SharedCredentials
              .keyFilePath(Some(f), path("apiKeyFile"))
              .left
              .map(e => NonEmptyChain.one(Problem(path("apiKeyFile"), e.message)))
              .flatMap {
                case None => Right(None)
                case Some(p) =>
                  val provider = ApiKeyProvider.file(p)
                  provider
                    .current()
                    .left
                    .map(e => NonEmptyChain.one(Problem(path("apiKeyFile"), s"${path("apiKeyFile")}: ${e.message}")))
                    .map(_ => Some(provider))
              }
          case (None, None) => Right(None)
        }
      }
  }

  /** The timeout of a section that sets none: the code factories' default. */
  private val DefaultTimeout: FiniteDuration = MCPServerConfig.stdio("default", Seq("default")).timeout

  private def sectionPath(name: String): String = ConfigUtil.joinPath((Path.split('.').toList :+ name).asJava)

  /** `raw` cut to [[MaxQuoted]] characters. */
  private def cut(raw: String): String =
    if (raw.length <= MaxQuoted) raw else s"${raw.take(MaxQuoted)}... (${raw.length} characters)"

  /** `raw` in quotes, cut to [[MaxQuoted]] characters. */
  private def quoted(raw: String): String = s"'${cut(raw)}'"

  private def typeName(t: ConfigValueType): String = t.name.toLowerCase(Locale.ROOT)

  /** The error for a section that throws as it is read: its exception's class only, as a message may quote a value. */
  private def unreadable(at: String, e: Throwable): ConfigurationError =
    ConfigurationError(s"$at could not be read (${e.getClass.getName})", Seq(at))

  /** The edit distance between `a` and `b`. */
  private def distance(a: String, b: String): Int = {
    val row = Array.tabulate(b.length + 1)(identity)
    a.indices.foreach { i =>
      var diagonal = row(0)
      row(0) = i + 1
      b.indices.foreach { j =>
        val above = row(j + 1)
        row(j + 1) = math.min(math.min(row(j) + 1, above + 1), diagonal + (if (a(i) == b(j)) 0 else 1))
        diagonal = above
      }
    }
    row(b.length)
  }
}
