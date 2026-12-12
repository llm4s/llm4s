package org.llm4s.eval

import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.llm4s.types.ProviderModelTypes.ModelName
import org.w3c.dom.{ Document, Element }

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import javax.xml.parsers.DocumentBuilderFactory

/**
 * `JUnitReport` (docs/design/llm4s-eval.md, "Baselines and CI"): one test case per threshold and per newly failing
 * case, plus the checks every verdict makes (the run is complete, the baseline is one update would write, no baseline case is bad now, scorers unchanged).
 */
class JUnitReportSpec extends AnyFlatSpec with Matchers with EitherValues {

  import RegressionSpec._

  private def parse(xml: String): Document =
    DocumentBuilderFactory
      .newInstance()
      .newDocumentBuilder()
      .parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)))

  private def testcases(doc: Document): Vector[Element] = {
    val nodes = doc.getElementsByTagName("testcase")
    Vector.tabulate(nodes.getLength)(i => nodes.item(i).asInstanceOf[Element])
  }

  private def failed(e: Element): Boolean = e.getElementsByTagName("failure").getLength > 0

  private val thresholds = Seq(Threshold.MaxDrop("judge", 0.1), Threshold.NoNewFailures("exact"))

  "JUnitReport.render" should "give a passing test case per threshold and per check when the verdict passed" in {
    val r     = record(Seq(ok("a", "exact" -> P, "judge" -> G(0.8)), ok("b", "exact" -> P, "judge" -> G(0.8))))
    val doc   = parse(JUnitReport.render("support bot", thresholds, Regression.check(r, r, thresholds)))
    val suite = doc.getDocumentElement
    suite.getTagName shouldBe "testsuite"
    suite.getAttribute("name") shouldBe "support bot"
    // four checks since the baseline rule got its own test case
    suite.getAttribute("tests") shouldBe "6"
    suite.getAttribute("failures") shouldBe "0"
    testcases(doc).size shouldBe 6
    testcases(doc).exists(failed) shouldBe false
  }

  it should "fail the checks and thresholds that failed, with one more failing test case per newly failing case" in {
    val baseline = record(Seq(ok("a", "exact" -> P, "judge" -> G(0.8)), ok("b", "exact" -> P, "judge" -> G(0.8))))
    val current = record(
      Seq(ok("a", "exact" -> F, "judge" -> G(0.2)), ok("b", "exact" -> F, "judge" -> G(0.2))),
      scorers = Seq(fp("exact"), fp("judge")),
      outcome = RunOutcome.Partial("maxCost 1 reached")
    )
    val verdict = Regression.check(current, baseline, thresholds)
    val doc     = parse(JUnitReport.render("support bot", thresholds, verdict))
    // the four built-in checks: run is complete (fails), the baseline is one update would write (passes), no baseline
    // case is bad now and no added case lacks an output or has a judge error (passes), scorers are unchanged
    // (passes); then MaxDrop (fails), NoNewFailures (fails), and cases a and b (fail)
    doc.getDocumentElement.getAttribute("tests") shouldBe "8"
    doc.getDocumentElement.getAttribute("failures") shouldBe "5"
    val failing = testcases(doc).filter(failed).map(_.getAttribute("name"))
    failing.size shouldBe 5
    failing.exists(_.contains("maxCost 1 reached")) shouldBe false // the reason is in the failure, not the name
    testcases(doc)
      .filter(failed)
      .flatMap(e => Option(e.getElementsByTagName("failure").item(0)).map(_.getTextContent))
      .mkString should
      include("maxCost 1 reached")
    (failing should contain).allOf("exact: a", "exact: b")
  }

  it should "fail a test case for an incomparable metric" in {
    val baseline = record(Seq(ok("a", "exact" -> P, "judge" -> G(0.8))))
    val current  = record(Seq(ok("a", "exact" -> P, "judge" -> G(0.8))), scorers = Seq(fp("exact"), fp("judge", "2")))
    val doc      = parse(JUnitReport.render("s", Seq.empty, Regression.check(current, baseline, Seq.empty)))
    val failing  = testcases(doc).filter(failed)
    failing.size shouldBe 1
    failing.head.getElementsByTagName("failure").item(0).getTextContent should include("judge")
  }

  it should "escape markup and drop characters XML cannot hold, in the suite name, a case id and a failure body" in {
    val r    = record(Seq(ok("a", "exact" -> P)), scorers = Seq(fp("exact")))
    val name = "a <b> & \"c\" 'd' \u0001\ud800"
    val doc  = parse(JUnitReport.render(name, Seq.empty, Regression.check(r, r, Seq.empty)))
    doc.getDocumentElement.getAttribute("name") shouldBe "a <b> & \"c\" 'd' ??"
    // #3729 review: a case id with markup, passing in the baseline and failing now, names a test case and a failure
    val id       = "x<&>\"'\u0002"
    val exact    = Seq(fp("exact"))
    val baseline = record(Seq(ok(id, "exact" -> P)), exact)
    val current  = record(Seq(ok(id, "exact" -> F)), exact)
    val ts       = Seq(Threshold.NoNewFailures("exact"))
    val caseDoc  = parse(JUnitReport.render("s", ts, Regression.check(current, baseline, ts)))
    val perCase  = testcases(caseDoc).find(_.getAttribute("name") == "exact: x<&>\"'?")
    perCase.isDefined shouldBe true
    perCase.get
      .getElementsByTagName("failure")
      .item(0)
      .getTextContent shouldBe "x<&>\"'? passed in the baseline and fails now"
  }

  "JUnitReport.write" should "write the report, creating its directories" in {
    val r    = record(Seq(ok("a", "exact" -> P)), scorers = Seq(fp("exact")))
    val v    = Regression.check(r, r, Seq.empty)
    val path = Files.createTempDirectory("junit").resolve("target/eval/s.xml")
    JUnitReport.write("s", Seq.empty, v, path).value
    new String(Files.readAllBytes(path), StandardCharsets.UTF_8) shouldBe JUnitReport.render("s", Seq.empty, v)
  }

  it should "say why it cannot write" in {
    val file   = Files.createTempFile("junit", ".xml")
    val r      = record(Seq.empty, scorers = Seq.empty)
    val target = file.resolve("x.xml")
    val e      = JUnitReport.write("s", Seq.empty, Regression.check(r, r, Seq.empty), target).left.toOption.get
    e.message should include(s"cannot write $target")
    (e.message should not).endWith("null")
  }

  "JUnitReport.render" should "name the judge model that changed in an incomparable metric's failure" in {
    val baseline = record(
      Seq(ok("a", "judge" -> G(0.8))),
      Seq(ScorerFingerprint("judge", "1", Some(JudgeRecord(ModelName("j1"), "r"))))
    )
    val current = record(
      Seq(ok("a", "judge" -> G(0.8))),
      Seq(ScorerFingerprint("judge", "1", Some(JudgeRecord(ModelName("j2"), "r"))))
    )
    val doc  = parse(JUnitReport.render("s", Seq.empty, Regression.check(current, baseline, Seq.empty)))
    val text = testcases(doc).filter(failed).head.getElementsByTagName("failure").item(0).getTextContent
    text should include("judge model j1 to j2")
  }

  it should "give a threshold listed twice, and its newly failing cases, one test case each" in {
    val exactOnly = Seq(fp("exact"))
    val baseline  = record(Seq(ok("a", "exact" -> P)), exactOnly)
    val current   = record(Seq(ok("a", "exact" -> F)), exactOnly)
    val twice     = Seq(Threshold.NoNewFailures("exact"), Threshold.NoNewFailures("exact"))
    val names = testcases(parse(JUnitReport.render("s", twice, Regression.check(current, baseline, twice))))
      .map(_.getAttribute("name"))
    names.distinct shouldBe names
    names.size shouldBe 6 // four checks, the threshold, and case a
  }

  it should "fail the scorers check for a metric only the baseline has, and keep thresholds that differ apart" in {
    val baseline = record(Seq(ok("a", "exact" -> P, "judge" -> G(0.8))))
    val current  = record(Seq(ok("a", "exact" -> P)), Seq(fp("exact")))
    val ts       = Seq(Threshold.MinPassRate("exact", 0.5), Threshold.MinPassRate("exact", 0.50001))
    val doc      = parse(JUnitReport.render("s", ts, Regression.check(current, baseline, ts)))
    val failing  = testcases(doc).filter(failed)
    failing.size shouldBe 1
    failing.head.getElementsByTagName("failure").item(0).getTextContent should include("judge")
    val names = testcases(doc).map(_.getAttribute("name"))
    names.distinct shouldBe names
    names.size shouldBe 6 // four checks since the baseline rule got its own test case
  }

  it should "show a NaN threshold listed twice as one failing test case, though NaN equals nothing" in {
    val r     = record(Seq(ok("a", "exact" -> P, "judge" -> G(0.8))))
    val twice = Seq(Threshold.MinMean("judge", Double.NaN), Threshold.MinMean("judge", Double.NaN))
    val v     = Regression.check(r, r, twice)
    v.failures.size shouldBe 1
    val doc     = parse(JUnitReport.render("s", twice, v))
    val failing = testcases(doc).filter(failed).map(_.getAttribute("name"))
    failing shouldBe Vector(Threshold.MinMean("judge", Double.NaN).describe)
    testcases(doc).size shouldBe 5 // four checks since the baseline rule got its own test case
  }

  it should "give the baseline rule its own test case, apart from the errors rule" in {
    val baseline = record(Seq(missing("a"), ok("b", "exact" -> P)), Seq(fp("exact")))
    val current  = record(Seq(ok("a", "exact" -> P), ok("b", "exact" -> P)), Seq(fp("exact")))
    val doc      = parse(JUnitReport.render("s", Seq.empty, Regression.check(current, baseline, Seq.empty)))
    testcases(doc).filter(failed).map(_.getAttribute("name")) shouldBe Vector("the baseline is one update would write")
  }

  it should "put a judge error on an added case in the errors rule's test case" in {
    val baseline = record(Seq(ok("a", "judge" -> G(0.9))), Seq(judgeFp))
    val current  = record(Seq(ok("a", "judge" -> G(0.9)), ok("z", "judge" -> E("429"))), Seq(judgeFp))
    val doc      = parse(JUnitReport.render("s", Seq.empty, Regression.check(current, baseline, Seq.empty)))
    val failing  = testcases(doc).filter(failed)
    failing.map(_.getAttribute("name")) shouldBe
      Vector("no baseline case is bad now, no added case lacks an output or has a judge error")
    failing.head.getElementsByTagName("failure").item(0).getTextContent should include("z")
  }

  // #3729 review, point 2: a threshold not checked must not show as a pass
  it should "mark a relative threshold on an incomparable metric skipped, with the reason" in {
    def judgeOf(model: String) = Seq(ScorerFingerprint("judge.x", "1", Some(JudgeRecord(ModelName(model), "r"))))
    val baseline               = record(Seq(ok("a", "judge.x" -> G(0.8))), judgeOf("j1"))
    val current                = record(Seq(ok("a", "judge.x" -> G(0.8))), judgeOf("j2"))
    val ts                     = Seq(Threshold.MaxDrop("judge.x", 0.05))
    val doc                    = parse(JUnitReport.render("s", ts, Regression.check(current, baseline, ts)))
    testcases(doc).filter(failed).map(_.getAttribute("name")) shouldBe Vector("scorers are unchanged")
    val skipped = testcases(doc).filter(_.getElementsByTagName("skipped").getLength > 0)
    skipped.map(_.getAttribute("name")) shouldBe Vector(Threshold.MaxDrop("judge.x", 0.05).describe)
    skipped.head.getElementsByTagName("skipped").item(0).asInstanceOf[Element].getAttribute("message") shouldBe
      "not compared: the scorer changed (judge model j1 to j2)"
    doc.getDocumentElement.getAttribute("skipped") shouldBe "1"
  }
}
