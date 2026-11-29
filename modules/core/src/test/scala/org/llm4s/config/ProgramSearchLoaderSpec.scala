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

  "The reference configuration" should "bind llm4s.process.path to the host's PATH when it has one" in {
    val host = ProgramSearchLoader.host()
    host.path.isDefined shouldBe ConfigFactory.load().hasPath("llm4s.process.path")
  }
}
