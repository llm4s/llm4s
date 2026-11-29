// scalafix:off DisableSyntax.NoConfigFactory
package org.llm4s.config

import com.typesafe.config.ConfigFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.file.Paths

/** The host's program search comes from configuration, never the environment (#3059). */
class ProgramSearchLoaderSpec extends AnyFlatSpec with Matchers {

  "ProgramSearchLoader.fromConfig" should "read PATH and the POSIX facts from configuration" in {
    val search = ProgramSearchLoader.fromConfig(
      ConfigFactory.parseString(
        """llm4s.process.path = "/usr/bin:/bin"
          |os.name = "Linux"
          |user.dir = "/work"
          |java.home = "/opt/jdk"
          |""".stripMargin
      )
    )
    search.windows shouldBe false
    search.path shouldBe Some("/usr/bin:/bin")
    search.systemDirectories shouldBe Nil
    search.workingDirectory shouldBe Some(Paths.get("/work"))
    search.javaDirectory shouldBe Some(Paths.get("/opt/jdk").resolve("bin"))
  }

  it should "take the Windows directories from SystemRoot, falling back to C:\\Windows" in {
    val windows = ProgramSearchLoader.fromConfig(ConfigFactory.parseString("os.name = \"Windows 11\""))
    windows.windows shouldBe true
    windows.systemDirectories shouldBe Seq(Paths.get("C:\\Windows").resolve("System32"), Paths.get("C:\\Windows"))
    windows.path shouldBe None
  }

  "The host's program search" should "find the host's PATH, in whatever case its environment names it (#3349)" in {
    // scalafix:off DisableSyntax.NoSystemGetenv
    val named =
      scala.jdk.CollectionConverters.MapHasAsScala(System.getenv()).asScala.filter(_._1.equalsIgnoreCase("path"))
    // scalafix:on DisableSyntax.NoSystemGetenv
    val host = ProgramSearchLoader.host()
    // the next CI log shows the cause, if any: the variable's own names, what configuration bound, what the search has
    val loaded = pureconfig.ConfigSource.default.config()
    withClue(
      s"environment: ${named.keys.mkString(", ")}; " +
        s"config: ${loaded
            .map(c => if (c.hasPath("llm4s.process")) c.getConfig("llm4s.process").root.render() else "no llm4s.process")
            .left
            .map(_.prettyPrint())}; " +
        s"search: $host"
    ) {
      host.windows shouldBe System.getProperty("os.name").startsWith("Windows")
      host.path.isDefined shouldBe named.values.exists(_.trim.nonEmpty)
    }
  }

  it should "bind the Windows spellings Path and SystemRoot, which Typesafe Config's copy of the environment keeps" in {
    // core's own process block, resolved against an environment as Windows names it: `Path`, not `PATH`
    val process = ConfigFactory
      .parseResources(getClass.getClassLoader, "reference.conf")
      .withOnlyPath("llm4s.process")
    def resolved(env: Map[String, String]) =
      ProgramSearchLoader.fromConfig(
        process
          .withFallback(ConfigFactory.parseMap(scala.jdk.CollectionConverters.MapHasAsJava(env).asJava))
          .withFallback(ConfigFactory.parseString("os.name = \"Windows Server 2022\""))
          .resolve(com.typesafe.config.ConfigResolveOptions.noSystem())
      )
    val windows =
      resolved(Map("Path" -> "C:\\Program Files\\Git\\usr\\bin;C:\\Program Files\\Git\\cmd", "SystemRoot" -> "D:\\Win"))
    windows.path shouldBe Some("C:\\Program Files\\Git\\usr\\bin;C:\\Program Files\\Git\\cmd")
    // read as bound (on a POSIX host `D:\\Win` is not absolute, so the search itself falls back to C:\\Windows)
    process
      .withFallback(
        ConfigFactory.parseMap(scala.jdk.CollectionConverters.MapHasAsJava(Map("SystemRoot" -> "D:\\Win")).asJava)
      )
      .resolve(com.typesafe.config.ConfigResolveOptions.noSystem())
      .getString("llm4s.process.systemRoot") shouldBe "D:\\Win"
    // a POSIX host's PATH, and PATH over any other spelling when both are there
    resolved(Map("PATH" -> "/usr/bin")).path shouldBe Some("/usr/bin")
    resolved(Map("Path" -> "a", "PATH" -> "/usr/bin")).path shouldBe Some("/usr/bin")
  }
}
