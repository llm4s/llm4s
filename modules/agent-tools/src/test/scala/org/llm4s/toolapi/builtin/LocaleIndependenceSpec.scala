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

  /** A number conversion in the `f` interpolator, such as `%6d` or `%.2f`. */
  private val NumberConversion = """%[-+0,(#]*[0-9]*(\.[0-9]+)?[dfeEgG]""".r

  /**
   * `toLowerCase` / `toUpperCase` without arguments, `String.format` / `"...".format` without a locale, and the `f`
   * interpolator with a number conversion (`f"$n%6d"`, `f"$x%.2f"`), which cannot take one (#4125). `%x` and `%s` do
   * not depend on the locale.
   */
  private val DefaultLocaleCall =
    ("""\.to(Lower|Upper)Case\b(?!\s*\()|String\.format\((?!\s*(java\.util\.)?Locale\.)|"\s*\.format\(""" +
      """|(?<![A-Za-z0-9_])f".*""" + NumberConversion.regex).r

  /** An `f` interpolator in triple quotes, which may run over several lines. */
  private val TripleQuotedF = "(?s)(?<![A-Za-z0-9_])f\"\"\"(.*?)\"\"\"".r

  /**
   * The lines of `source`, counted from 1, that format with the default locale. Each line is searched on its own, and
   * an `f` interpolator in triple quotes as a whole: its number conversions can sit on a later line than its `f`.
   */
  private def offendingLines(source: String): Seq[Int] = {
    // `%%` is a percent sign, not the start of a conversion
    val text = source.replace("%%", "  ")
    val inOneLine = text.linesIterator.zipWithIndex.collect {
      case (line, i) if DefaultLocaleCall.findFirstIn(line).isDefined => i + 1
    }.toSeq
    val inTripleQuotes = for {
      literal    <- TripleQuotedF.findAllMatchIn(text).toSeq
      conversion <- NumberConversion.findAllMatchIn(literal.group(1))
    } yield text.take(literal.start(1) + conversion.start).count(_ == '\n') + 1
    (inOneLine ++ inTripleQuotes).distinct.sorted
  }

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
        val source = Files.readString(file)
        val lines  = source.linesIterator.toVector
        offendingLines(source).map(n => s"${GuideMirror.root.relativize(file)}:$n: ${lines(n - 1).trim}")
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

  it should "catch a number conversion on a later line of an f interpolator in triple quotes" in {
    val quotes = "\"\"\""
    val source = Seq(
      "val report =",
      s"  f${quotes}Files: $$count%6d",
      "     |Share: $share%.1f%% of all",
      "     |Name:  $name%-20s",
      s"     |$quotes.stripMargin"
    ).mkString("\n")
    offendingLines(source) shouldBe Seq(2, 3)
    offendingLines(s"f$quotes$$name%-20s\n100%% done\n$$code%04x$quotes") shouldBe empty
  }

  it should "read %% as a percent sign, across lines and in one line" in {
    val quotes = "\"\"\""
    offendingLines(s"f${quotes}Done:\n50%%d$quotes") shouldBe empty
    offendingLines(s"f${quotes}50%%d$quotes") shouldBe empty
    offendingLines(s"f${quotes}Share:\n50%% of $$count%d$quotes") shouldBe Seq(2)
  }

}
