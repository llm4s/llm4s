import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.Locale

/** Tests of `project/SamplesCatalogue.scala`, run with `sbt "reload plugins" test` (CI's quick checks). */
class SamplesCatalogueSpec extends AnyFlatSpec with Matchers {

  "readsArgs" should "see a main that reads its command line" in {
    SamplesCatalogue.readsArgs("def main(args: Array[String]): Unit = { val p = args.headOption }") shouldBe true
    SamplesCatalogue.readsArgs("""val live = args.contains("--live")""") shouldBe true
    SamplesCatalogue.readsArgs("Option(args).flatMap(_.headOption)") shouldBe true
    SamplesCatalogue.readsArgs("TutorialRunner.run(args, scripted())(client => ...)") shouldBe true
    SamplesCatalogue.readsArgs("database(args.toVector) match {") shouldBe true
    SamplesCatalogue.readsArgs("String q = args.length > 1 ? args[1] : \"x\";") shouldBe true
    SamplesCatalogue.readsArgs("@main def Inspect(path: String): Unit = ()") shouldBe true
  }

  it should "not count a tool's arguments, a no-argument @main or a comment" in {
    SamplesCatalogue.readsArgs("def main(args: Array[String]): Unit = run()") shouldBe false
    SamplesCatalogue.readsArgs("AgentTool(spec) { (args, _) => pay(args.to, args.amount) }") shouldBe false
    SamplesCatalogue.readsArgs(
      ".withResources(args => Vector(ToolResource(Operation.Write, args.path)))"
    ) shouldBe false
    SamplesCatalogue.readsArgs("val r = args.operation match { case _ => 1 }") shouldBe false
    SamplesCatalogue.readsArgs("@main def ChatTuiMain(): Unit = ()") shouldBe false
    SamplesCatalogue.readsArgs("/** Run with args.headOption as the path. */\n// args.contains(\"--x\")") shouldBe false
  }

  // A doc comment as `docAbove` gives it: without its `/**` and `*/`.
  "runTag" should "read a command, over more than one line, without backticks" in {
    val doc =
      """
        | * A sample.
        | *
        | * @run `sbt "samples/runMain a.B <dataset-path>
        | *   [--quick]"`
        | """.stripMargin
    SamplesCatalogue.runTag(doc) shouldBe Some("""sbt "samples/runMain a.B <dataset-path> [--quick]"""")
    SamplesCatalogue.runTag(" A sample. ") shouldBe None
  }

  "anchors and descriptions" should "not depend on the JVM's locale" in {
    val saved = Locale.getDefault
    try {
      Locale.setDefault(Locale.forLanguageTag("tr-TR"))
      "I".toLowerCase shouldBe "ı" // the locale is in force: a dotless i
      SamplesCatalogue.kramdownId("Image Generation") shouldBe "image-generation"
      SamplesCatalogue.description(" Uses I.E. style, i.e. INLINE. Then more. ") shouldBe
        "Uses I.E. style, i.e. INLINE."
    } finally Locale.setDefault(saved)
  }
}
