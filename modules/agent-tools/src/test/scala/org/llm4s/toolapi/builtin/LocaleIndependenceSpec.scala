package org.llm4s.toolapi.builtin

import org.llm4s.testutil.GuideMirror
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.file.Files
import scala.jdk.CollectionConverters._

/**
 * The tools read their parameters the same way whatever the JVM's default locale is (#3065): under `tr-TR`,
 * `"DIVIDE".toLowerCase` is `"dıvıde"`, so a case change or a formatted number that uses the default locale breaks a
 * call on a Turkish host. Every case change in the module names its locale, and this spec fails one that does not.
 */
class LocaleIndependenceSpec extends AnyFlatSpec with Matchers {

  private val Sources = "modules/agent-tools/src/main/scala"

  /** `toLowerCase` / `toUpperCase` without arguments, and `String.format` / `"...".format` without a locale. */
  private val DefaultLocaleCall =
    """\.to(Lower|Upper)Case\b(?!\s*\()|String\.format\((?!\s*(java\.util\.)?Locale\.)|"\s*\.format\(""".r

  "Every case change and number format in llm4s-agent-tools" should "name its locale" in {
    val root = GuideMirror.root.resolve(Sources)
    val offenders = Files
      .walk(root)
      .iterator()
      .asScala
      .filter(_.toString.endsWith(".scala"))
      .toVector
      .sorted
      .flatMap { file =>
        Files.readAllLines(file).asScala.zipWithIndex.collect {
          case (line, i) if DefaultLocaleCall.findFirstIn(line).isDefined =>
            s"${GuideMirror.root.relativize(file)}:${i + 1}: ${line.trim}"
        }
      }
    withClue(offenders.mkString("\n"))(offenders shouldBe empty)
  }

}
