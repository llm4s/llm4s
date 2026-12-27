package org.llm4s.eval

import org.llm4s.error.ProcessingError
import org.llm4s.eval.dataset.{ Dataset, DatasetId, Example, ExampleId }
import org.scalatest.BeforeAndAfterEach
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, Path }
import java.time.Instant
import java.util.Comparator
import scala.jdk.CollectionConverters.*

/**
 * `DatasetFile` (docs/design/llm4s-eval.md, "Datasets"): a golden set on disk as JSONL. Unlike
 * `DatasetStore.importJsonl`, which skips a bad line, a read refuses the file and names the line.
 * Runs on Windows too (project/PlatformTests.scala): it writes files and reads CRLF line endings.
 */
class DatasetFileSpec extends AnyFlatSpec with Matchers with BeforeAndAfterEach {

  private var dir: Path = _

  override def beforeEach(): Unit = dir = Files.createTempDirectory("dataset-file-spec")

  override def afterEach(): Unit = {
    val paths = Files.walk(dir)
    paths.sorted(Comparator.reverseOrder[Path]()).forEach(p => Files.deleteIfExists(p))
    paths.close()
  }

  private def file(name: String, text: String): Path = {
    val p = dir.resolve(name)
    Files.write(p, text.getBytes(StandardCharsets.UTF_8))
    p
  }

  private def read(p: Path): String = new String(Files.readAllBytes(p), StandardCharsets.UTF_8)

  private def ds[I, R](examples: Example[I, R]*): Dataset[I, R] =
    Dataset[I, R](
      id = DatasetId("d"),
      name = "golden",
      description = "",
      examples = examples.toList,
      createdAt = Instant.EPOCH
    )

  private val one = Example[String, String](
    ExampleId("q1"),
    "What is 2+2?",
    Some("4"),
    Set("math", "easy"),
    Map("source" -> "hand")
  )
  private val two = Example[String, String](ExampleId("q0"), "Say \"hi\"\n", None)

  private def failure(text: String): String = {
    val p = file("bad.jsonl", text)
    DatasetFile.readJsonl[String, String](p, "bad") match {
      case Left(err) => err.message
      case Right(d)  => fail(s"expected a Left, read $d")
    }
  }

  private val good = """{"id":"ok","input":"x"}"""

  "DatasetFile.writeJsonl" should "write one canonical line per example, in the dataset's order, each ending in \\n" in {
    val p = dir.resolve("out.jsonl")
    DatasetFile.writeJsonl(ds(one, two), p) shouldBe Right(())
    read(p) shouldBe
      """{"id":"q1","input":"What is 2+2?","metadata":{"source":"hand"},"referenceOutput":"4","tags":["easy","math"]}""" +
      "\n" +
      """{"id":"q0","input":"Say \"hi\"\n","metadata":{},"referenceOutput":null,"tags":[]}""" + "\n"
  }

  it should "replace an existing file" in {
    val p = file("out.jsonl", "old content\n")
    DatasetFile.writeJsonl(ds(two), p) shouldBe Right(())
    (read(p) should not).include("old content")
    DatasetFile.readJsonl[String, String](p, "golden").map(_.examples) shouldBe Right(List(two))
  }

  it should "leave only the target file in its directory: the temporary file it writes first is moved into place" in {
    val p = file("golden.jsonl", "old content\n")
    DatasetFile.writeJsonl(ds(one, two), p) shouldBe Right(())
    DatasetFile.writeJsonl(ds(two), p) shouldBe Right(())
    val listing = Files.list(dir)
    val names   = listing.iterator().asScala.map(_.getFileName.toString).toList
    listing.close()
    names shouldBe List("golden.jsonl")
    DatasetFile.readJsonl[String, String](p, "golden").map(_.examples) shouldBe Right(List(two))
  }

  private def posix: Boolean = dir.getFileSystem.supportedFileAttributeViews.contains("posix")

  // Symbolic links and POSIX modes: skipped where the file system has no POSIX view (Windows).
  it should "write through a symbolic link: the link stays a link and the file it points to gets the new content" in {
    assume(posix, "no POSIX file system")
    val real = file("real.jsonl", "old content\n")
    val link = Files.createSymbolicLink(dir.resolve("golden.jsonl"), Path.of("real.jsonl"))
    DatasetFile.writeJsonl(ds(two), link) shouldBe Right(())
    Files.isSymbolicLink(link) shouldBe true
    Files.readSymbolicLink(link) shouldBe Path.of("real.jsonl")
    DatasetFile.readJsonl[String, String](real, "golden").map(_.examples) shouldBe Right(List(two))
    val listing = Files.list(dir)
    val names   = listing.iterator().asScala.map(_.getFileName.toString).toList.sorted
    listing.close()
    names shouldBe List("golden.jsonl", "real.jsonl")
  }

  it should "keep an existing file's POSIX permissions" in {
    assume(posix, "no POSIX file system")
    val p    = file("golden.jsonl", "old content\n")
    val mode = java.nio.file.attribute.PosixFilePermissions.fromString("rw-rw-r--")
    Files.setPosixFilePermissions(p, mode)
    DatasetFile.writeJsonl(ds(two), p) shouldBe Right(())
    Files.getPosixFilePermissions(p) shouldBe mode
    DatasetFile.readJsonl[String, String](p, "golden").map(_.examples) shouldBe Right(List(two))
  }

  it should "write to a relative path, whose parent is the working directory" in {
    val name = s"dataset-file-spec-${java.util.UUID.randomUUID()}.jsonl"
    val p    = Path.of(name)
    val res  = DatasetFile.writeJsonl(ds(two), p)
    val back = DatasetFile.readJsonl[String, String](p, "golden").map(_.examples)
    Files.deleteIfExists(p)
    res shouldBe Right(())
    back shouldBe Right(List(two))
  }

  it should "write an empty dataset as an empty file" in {
    val p = dir.resolve("empty.jsonl")
    DatasetFile.writeJsonl(ds[String, String](), p) shouldBe Right(())
    read(p) shouldBe ""
  }

  it should "refuse a dataset with a repeated id, and write nothing" in {
    val p      = dir.resolve("dup.jsonl")
    val result = DatasetFile.writeJsonl(ds(one, two, one.copy(input = "other")), p)
    result.isLeft shouldBe true
    result.left.map(_.message).swap.toOption.get should include("q1")
    Files.exists(p) shouldBe false
  }

  it should "return a Left naming the example when a writer throws, and leave the file as it was" in {
    final case class Fragile(text: String)
    val refused = new IllegalStateException("cannot encode bad")
    implicit val w: upickle.default.Writer[Fragile] =
      upickle.default.writer[String].comap[Fragile](f => if (f.text == "bad") throw refused else f.text)

    val fine         = Example[Fragile, Fragile](ExampleId("fine"), Fragile("x"), Some(Fragile("y")))
    val badInput     = Example[Fragile, Fragile](ExampleId("q7"), Fragile("bad"), None)
    val badReference = Example[Fragile, Fragile](ExampleId("q7"), Fragile("x"), Some(Fragile("bad")))

    Seq(badInput, badReference).foreach { bad =>
      val p = file("golden.jsonl", "old content\n")
      DatasetFile.writeJsonl(ds(fine, bad), p) match {
        case Left(e: ProcessingError) =>
          e.message should include("golden.jsonl")
          e.message should include("q7")
          e.message should include("cannot encode bad")
          e.cause shouldBe Some(refused)
        case other => fail(s"expected a ProcessingError, got $other")
      }
      read(p) shouldBe "old content\n"
      val listing = Files.list(dir)
      val names   = listing.iterator().asScala.map(_.getFileName.toString).toList
      listing.close()
      names shouldBe List("golden.jsonl")
    }
  }

  it should "return a Left when the directory does not exist" in {
    val p = dir.resolve("missing").resolve("out.jsonl")
    DatasetFile.writeJsonl(ds(one), p).isLeft shouldBe true
  }

  "DatasetFile.readJsonl" should "read back what writeJsonl wrote, under the given name" in {
    val p = dir.resolve("rt.jsonl")
    DatasetFile.writeJsonl(ds(one, two), p) shouldBe Right(())
    val read = DatasetFile.readJsonl[String, String](p, "support")
    read.map(_.name) shouldBe Right("support")
    read.map(_.examples) shouldBe Right(List(one, two))
  }

  it should "keep the version: a written and re-read dataset has the same DatasetVersion" in {
    val p = dir.resolve("v.jsonl")
    DatasetFile.writeJsonl(ds(one, two), p) shouldBe Right(())
    DatasetFile.readJsonl[String, String](p, "golden").map(DatasetVersion.of(_)) shouldBe
      Right(DatasetVersion.of(ds(one, two)))
  }

  it should "decode input and referenceOutput to typed values" in {
    final case class Q(text: String, n: Int)
    implicit val qrw: upickle.default.ReadWriter[Q] = upickle.default.macroRW
    val p = file(
      "typed.jsonl",
      """{"id":"a","input":{"text":"hi","n":2},"referenceOutput":3}""" + "\n"
    )
    DatasetFile.readJsonl[Q, Int](p, "t").map(_.examples) shouldBe
      Right(List(Example[Q, Int](ExampleId("a"), Q("hi", 2), Some(3))))
  }

  it should "read a missing or null referenceOutput, tags and metadata as empty" in {
    val p = file(
      "opt.jsonl",
      """{"id":"a","input":"x"}""" + "\n" + """{"id":"b","input":"y","referenceOutput":null}""" + "\n"
    )
    DatasetFile.readJsonl[String, String](p, "o").map(_.examples) shouldBe Right(
      List(
        Example[String, String](ExampleId("a"), "x", None),
        Example[String, String](ExampleId("b"), "y", None)
      )
    )
  }

  it should "accept CRLF line endings, blank lines and a file without a final newline" in {
    val p = file(
      "crlf.jsonl",
      "{\"id\":\"a\",\"input\":\"x\"}\r\n\r\n   \n{\"id\":\"b\",\"input\":\"y\"}"
    )
    DatasetFile.readJsonl[String, String](p, "c").map(_.examples.map(_.id.value)) shouldBe Right(List("a", "b"))
  }

  it should "read an empty file as an empty dataset" in {
    DatasetFile.readJsonl[String, String](file("e.jsonl", ""), "e").map(_.examples) shouldBe Right(Nil)
  }

  it should "refuse a line that is not JSON, naming the file and the line" in {
    val msg = failure(good + "\n" + good.replace("ok", "ok2") + "\n{not json\n")
    msg should include("bad.jsonl")
    msg should include("line 3")
  }

  it should "count blank lines when it names a line" in {
    failure(good + "\n\n" + "[1,2]\n") should include("line 3")
  }

  it should "refuse a line that is not an object" in {
    failure("\"just a string\"\n") should include("line 1")
  }

  it should "refuse a missing id, or an id that is not a string" in {
    failure("""{"input":"x"}""" + "\n") should include("line 1")
    failure("""{"id":7,"input":"x"}""" + "\n") should include("line 1")
  }

  it should "refuse a missing input" in {
    failure(good + "\n" + """{"id":"b"}""" + "\n") should include("line 2")
  }

  it should "refuse an input or a referenceOutput that does not decode as the type asked for" in {
    // upickle's String reader also takes a JSON number (5 reads as "5"), so the refused input is an object
    failure("""{"id":"a","input":{"k":5}}""" + "\n") should include("line 1")
    failure(good + "\n" + """{"id":"b","input":"y","referenceOutput":[1]}""" + "\n") should include("line 2")
  }

  // upickle reads a JSON null as a Java null for String and as a null that unboxes to 0 for Int, so a null input
  // would be a case with no question in it: the silent hole DatasetFile exists to refuse.
  it should "refuse an input that is null, for a String and for an Int input" in {
    failure("""{"id":"a","input":null}""" + "\n") should include("line 1")
    failure(good + "\n" + """{"id":"b","input":null,"referenceOutput":"y"}""" + "\n") should include("line 2")
    val p = file("int.jsonl", """{"id":"a","input":1}""" + "\n" + """{"id":"b","input":null}""" + "\n")
    DatasetFile.readJsonl[Int, Int](p, "ints") match {
      case Left(err) =>
        err.message should include("line 2")
        err.message should include("null")
      case Right(d) => fail(s"expected a Left, read ${d.examples}")
    }
  }

  it should "read a null input as ujson.Null when the input type is ujson.Value" in {
    val p = file("raw.jsonl", """{"id":"a","input":null}""" + "\n")
    DatasetFile.readJsonl[ujson.Value, String](p, "raw").map(_.examples.map(_.input)) shouldBe Right(List(ujson.Null))
  }

  it should "read a null input as None when the input type is an Option, and a null referenceOutput as no reference" in {
    val p = file("opt.jsonl", """{"id":"a","input":null,"referenceOutput":null}""" + "\n")
    DatasetFile.readJsonl[Option[String], Int](p, "opt").map(_.examples) shouldBe
      Right(List(Example[Option[String], Int](ExampleId("a"), None, None)))
  }

  // A decision, not an accident: decoding is upickle's, which reads a JSON number or boolean into a String and a
  // numeric string into an Int.
  it should "decode leniently, as upickle's readers do" in {
    val p = file("lenient.jsonl", """{"id":"a","input":5,"referenceOutput":true}""" + "\n")
    DatasetFile.readJsonl[String, String](p, "l").map(_.examples) shouldBe
      Right(List(Example[String, String](ExampleId("a"), "5", Some("true"))))
    val q = file("lenient-int.jsonl", """{"id":"a","input":"5"}""" + "\n")
    DatasetFile.readJsonl[Int, Int](q, "l").map(_.examples.map(_.input)) shouldBe Right(List(5))
  }

  it should "refuse a file that starts with a byte order mark, saying so" in {
    val bom = 0xfeff.toChar.toString // U+FEFF, written as a number so the source holds no invisible character
    val msg = failure(bom + good + "\n")
    msg should include("line 1")
    msg should include("byte order mark")
  }

  it should "refuse tags that are not an array of strings, and metadata that is not an object of strings" in {
    failure("""{"id":"a","input":"x","tags":"t"}""" + "\n") should include("line 1")
    failure("""{"id":"a","input":"x","tags":["t",1]}""" + "\n") should include("line 1")
    failure("""{"id":"a","input":"x","metadata":[]}""" + "\n") should include("line 1")
    failure("""{"id":"a","input":"x","metadata":{"k":1}}""" + "\n") should include("line 1")
  }

  it should "refuse a repeated id, naming both lines" in {
    val msg = failure(good + "\n" + """{"id":"b","input":"y"}""" + "\n" + good + "\n")
    msg should include("ok")
    msg should include("line 1")
    msg should include("line 3")
  }

  it should "return a Left for a file that does not exist" in {
    DatasetFile.readJsonl[String, String](dir.resolve("nope.jsonl"), "n").isLeft shouldBe true
  }

  it should "return a Left for a file that is not UTF-8" in {
    val p = dir.resolve("latin1.jsonl")
    Files.write(p, Array[Byte](0x7b, 0xff.toByte, 0xfe.toByte, 0x7d, 0x0a))
    DatasetFile.readJsonl[String, String](p, "l").isLeft shouldBe true
  }
}
