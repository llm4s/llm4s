package org.llm4s.rag.evaluation

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, Path, Paths }
import java.util.concurrent.TimeUnit
import scala.collection.mutable.ListBuffer

/**
 * Datasets and reports are UTF-8 files whatever the JVM's default charset (#4060): each case runs
 * [[DefaultCharsetProbe]] in a child JVM started with `-Dfile.encoding=ISO-8859-1`, which cannot hold its text.
 */
class DefaultCharsetSpec extends AnyFlatSpec with Matchers {

  import DefaultCharsetProbe.{ codePoints, Text }

  private def classpath: String =
    sys.props
      .get("llm4s.test.classpathFile") // sbt 2's forked tests run in a worker: the build writes the classpath (#3191)
      .map(f => Files.readString(Paths.get(f)).trim)
      .getOrElse(System.getProperty("java.class.path"))

  /** The probe's output and exit code, run with ISO-8859-1 as its default charset. */
  private def probe(args: String*): (Int, String) = {
    val javaBin = Paths.get(System.getProperty("java.home"), "bin", "java").toString
    val command = Seq(
      javaBin,
      "-Dfile.encoding=ISO-8859-1",
      "-cp",
      classpath,
      DefaultCharsetProbe.getClass.getName.stripSuffix("$")
    ) ++ args
    val process = new ProcessBuilder(command*).redirectErrorStream(true).start()
    val output  = new String(process.getInputStream.readAllBytes(), StandardCharsets.UTF_8)
    process.waitFor(60, TimeUnit.SECONDS) shouldBe true
    (process.exitValue(), output.linesIterator.toList.lastOption.getOrElse("").trim)
  }

  private def withFile[A](suffix: String)(f: Path => A): A = {
    val dir = Files.createTempDirectory("llm4s-charset")
    try f(dir.resolve(s"data$suffix"))
    finally {
      val paths = ListBuffer.empty[Path]
      scala.util.Using.resource(Files.walk(dir))(_.forEach(p => paths += p))
      paths.reverse.foreach(p => Files.deleteIfExists(p))
    }
  }

  "The probe's JVM" should "have a default charset that cannot hold the text" in {
    probe("charset") shouldBe ((0, "ISO-8859-1"))
  }

  "TestDataset.save" should "write UTF-8 under a non-UTF-8 default charset (#4060)" in withFile(".json") { file =>
    probe("save-dataset", file.toString)._1 shouldBe 0
    TestDataset.fromJsonFile(file.toString).map(_.samples.head.question) shouldBe Right(Text)
  }

  "TestDataset.fromJsonFile" should "read UTF-8 under a non-UTF-8 default charset (#4060)" in withFile(".json") {
    file =>
      TestDataset.save(TestDataset("d", Seq(EvalSample(Text, "a", Seq("c")))), file.toString) shouldBe Right(())
      probe("load-dataset", file.toString) shouldBe ((0, codePoints(Text)))
  }

  "DatasetManager.load" should "read a TestDataset file as UTF-8 under a non-UTF-8 default charset (#4060)" in
    withFile(".json") { file =>
      TestDataset.save(TestDataset("d", Seq(EvalSample(Text, "a", Seq("c")))), file.toString) shouldBe Right(())
      probe("load-managed", file.toString) shouldBe ((0, codePoints(Text)))
    }

  "BenchmarkReport.save" should "write UTF-8 under a non-UTF-8 default charset (#4060)" in withFile(".json") { file =>
    probe("save-report", file.toString)._1 shouldBe 0
    new String(Files.readAllBytes(file), StandardCharsets.UTF_8) should include(Text)
  }
}
