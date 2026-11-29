// scalafix:off DisableSyntax.NoPureConfigDefault, DisableSyntax.NoSystemGetenv
package org.llm4s.config

import com.typesafe.config.Config
import org.llm4s.util.process.ProgramSearch
import pureconfig.ConfigSource

import java.nio.file.{ Path, Paths }
import scala.jdk.CollectionConverters.*
import scala.util.Try

/**
 * The host's `org.llm4s.util.process.ProgramSearch` (#3059), read from configuration rather than the environment:
 * `llm4s.process.path`, `systemRoot` and `windir`, which core's `reference.conf` binds to `${?PATH}`,
 * `${?SystemRoot}` and `${?windir}`, and the `os.name`, `user.dir` and `java.home` system properties, which Typesafe
 * Config layers over every configuration it loads.
 */
private[llm4s] object ProgramSearchLoader {

  /** The search `config` describes. */
  def fromConfig(config: Config): ProgramSearch = {
    def text(path: String): Option[String] =
      Try(Option.when(config.hasPath(path))(config.getString(path))).toOption.flatten.map(_.trim).filter(_.nonEmpty)
    def dir(path: String): Option[Path] = text(path).flatMap(d => Try(Paths.get(d)).toOption)
    val windows                         = text("os.name").exists(_.startsWith("Windows"))
    val systemDirectories =
      if (!windows) Nil
      else {
        val windowsDirectory = dir("llm4s.process.systemRoot")
          .orElse(dir("llm4s.process.windir"))
          .filter(_.isAbsolute)
          .getOrElse(Paths.get("C:\\Windows"))
        Seq(windowsDirectory.resolve("System32"), windowsDirectory)
      }
    ProgramSearch(
      windows = windows,
      systemDirectories = systemDirectories,
      path = text("llm4s.process.path"),
      workingDirectory = dir("user.dir"),
      javaDirectory = dir("java.home").map(_.resolve("bin"))
    )
  }

  private val logger = org.slf4j.LoggerFactory.getLogger(getClass)

  /**
   * The search of the host this JVM runs on: system properties, `application.conf` and every `reference.conf`.
   *
   * A configuration that does not load is logged, never read as a host with no `PATH` that is not Windows - the JVM's
   * own system properties still say which it is. And where `llm4s.process` binds no `PATH`, the host's environment is
   * read directly, ignoring case (#3349): Windows names the variable `Path`, and a Typesafe Config substitution that
   * missed it would leave every program unresolved. This is the one place the environment is read, at the edge, as
   * the runner and the shell tool read it before #3345.
   */
  def host(): ProgramSearch = {
    val loaded = ConfigSource.default.config() match {
      case Right(config) => Some(config)
      case Left(failures) =>
        logger.warn(
          s"Configuration did not load, so the program search uses system properties only: ${failures.prettyPrint()}"
        )
        None
    }
    // without a configuration, the JVM's own properties: whether this is Windows, its directory, java's
    def property(name: String): Option[String] = Option(System.getProperty(name)).map(_.trim).filter(_.nonEmpty)
    def bound(path: String): Boolean           = loaded.exists(_.hasPath(path))
    val search = loaded.fold {
      val windows = property("os.name").exists(_.startsWith("Windows"))
      ProgramSearch(
        windows = windows,
        systemDirectories =
          if (windows) Seq(Paths.get("C:\\Windows").resolve("System32"), Paths.get("C:\\Windows")) else Nil,
        path = None,
        workingDirectory = property("user.dir").flatMap(d => Try(Paths.get(d)).toOption),
        javaDirectory = property("java.home").flatMap(d => Try(Paths.get(d).resolve("bin")).toOption)
      )
    }(fromConfig)
    def env(name: String): Option[String] =
      Try(System.getenv()).toOption
        .flatMap(all =>
          Option(all.get(name)).orElse(all.asScala.collectFirst { case (k, v) if k.equalsIgnoreCase(name) => v })
        )
        .map(_.trim)
        .filter(_.nonEmpty)
    val systemDirectories =
      if (!search.windows || bound("llm4s.process.systemRoot") || bound("llm4s.process.windir"))
        search.systemDirectories
      else
        env("SystemRoot")
          .orElse(env("windir"))
          .flatMap(d => Try(Paths.get(d)).toOption)
          .filter(_.isAbsolute)
          .fold(search.systemDirectories)(dir => Seq(dir.resolve("System32"), dir))
    search.copy(path = search.path.orElse(env("PATH")), systemDirectories = systemDirectories)
  }
}
