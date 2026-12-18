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

  /**
   * `toLowerCase` / `toUpperCase` without arguments, `String.format` / `"...".format` without a locale, and the `f`
   * interpolator with a number conversion (`f"$n%6d"`, `f"$x%.2f"`), which cannot take one (#4125). `%x` and `%s` do
   * not depend on the locale.
   */
  private val DefaultLocaleCall =
    ("""\.to(Lower|Upper)Case\b(?!\s*\()|String\.format\((?!\s*(java\.util\.)?Locale\.)|"\s*\.format\(""" +
      """|(?<![A-Za-z0-9_])f".*%[-+0,(#]*[0-9]*(\.[0-9]+)?[dfeEgG]""").r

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

  "The check" should "catch a number conversion in the f interpolator, and leave hex and strings alone" in {
    def caught(line: String): Boolean = DefaultLocaleCall.findFirstIn(line).isDefined
    caught("""val line = f"${first + i}%6d\t$text"""") shouldBe true
    caught("""println(f"cost $$$cost%.6f")""") shouldBe true
    caught("""f"${"Total"}%-15s ${seconds}%.2fs"""") shouldBe true
    caught("""f"U+${c.toInt}%04X"""") shouldBe false
    caught("""f"$name%-20s $value"""") shouldBe false
    caught("""s"$done%% done"""") shouldBe false
  }

}
