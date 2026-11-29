// scalafix:off DisableSyntax.NoPureConfigDefault
package org.llm4s.config

import com.typesafe.config.Config
import org.llm4s.util.process.ProgramSearch
import pureconfig.ConfigSource

import java.nio.file.{ Path, Paths }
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

  /** The search of the host this JVM runs on: system properties, `application.conf` and every `reference.conf`. */
  def host(): ProgramSearch =
    ConfigSource.default.config().toOption.fold(ProgramSearch(false, Nil, None, None, None))(fromConfig)
}
