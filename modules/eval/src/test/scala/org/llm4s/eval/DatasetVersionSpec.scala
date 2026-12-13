package org.llm4s.eval

import org.llm4s.eval.dataset.{ Dataset, DatasetId, Example, ExampleId }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant

/**
 * `DatasetVersion.of` (docs/design/llm4s-eval.md, "Datasets"): the sha-256 of the examples' canonical JSONL, one line
 * per example, sorted by id.
 */
class DatasetVersionSpec extends AnyFlatSpec with Matchers {

  private def ds[I, R](examples: Example[I, R]*): Dataset[I, R] =
    Dataset[I, R](
      id = DatasetId("d"),
      name = "n",
      description = "",
      examples = examples.toList,
      createdAt = Instant.EPOCH
    )

  private def sha256Hex(s: String): String =
    MessageDigest
      .getInstance("SHA-256")
      .digest(s.getBytes(StandardCharsets.UTF_8))
      .map(b => f"${b & 0xff}%02x")
      .mkString

  private val exA = Example[ujson.Value, String](
    id = ExampleId("a"),
    input = ujson.Num(1),
    referenceOutput = Some("y"),
    tags = Set("t2", "t1"),
    metadata = Map("k" -> "v", "j" -> "w")
  )
  private val exB = Example[ujson.Value, String](
    id = ExampleId("b"),
    input = ujson.Str("x \"q\"\n"),
    referenceOutput = None
  )

  "DatasetVersion.of" should "be the sha-256 of the canonical lines, sorted by id, each ending in a newline" in {
    val expected =
      """{"id":"a","input":1,"metadata":{"j":"w","k":"v"},"referenceOutput":"y","tags":["t1","t2"]}""" + "\n" +
        """{"id":"b","input":"x \"q\"\n","metadata":{},"referenceOutput":null,"tags":[]}""" + "\n"
    DatasetVersion.of(ds(exB, exA)).value shouldBe sha256Hex(expected)
  }

  it should "be 64 lowercase hex characters" in {
    (DatasetVersion.of(ds(exA)).value should fullyMatch).regex("[0-9a-f]{64}")
  }

  it should "not depend on the order of the examples, tags, metadata or input object keys" in {
    val reordered = exA.copy(
      tags = Set("t1", "t2"),
      metadata = Map("j" -> "w", "k" -> "v")
    )
    DatasetVersion.of(ds(exA, exB)) shouldBe DatasetVersion.of(ds(exB, reordered))

    val objOne = exB.copy(input = ujson.Obj("p" -> 1, "q" -> ujson.Obj("y" -> 1, "x" -> 2)))
    val objTwo = exB.copy(input = ujson.Obj("q" -> ujson.Obj("x" -> 2, "y" -> 1), "p" -> 1))
    DatasetVersion.of(ds(objOne)) shouldBe DatasetVersion.of(ds(objTwo))
  }

  it should "not depend on the dataset's id, name, description, schemas or timestamps" in {
    val other = ds(exA, exB).copy(
      id = DatasetId("other"),
      name = "other",
      description = "changed",
      inputSchema = Some(ujson.Obj("type" -> "string")),
      createdAt = Instant.parse("2026-01-01T00:00:00Z"),
      tags = Set("x")
    )
    DatasetVersion.of(other) shouldBe DatasetVersion.of(ds(exA, exB))
  }

  it should "change when any field of any example changes" in {
    val base = DatasetVersion.of(ds(exA, exB))
    val changed = Seq(
      ds(exA.copy(id = ExampleId("c")), exB),
      ds(exA.copy(input = ujson.Num(2)), exB),
      ds(exA.copy(referenceOutput = Some("z")), exB),
      ds(exA.copy(referenceOutput = None), exB),
      ds(exA.copy(tags = Set("t1")), exB),
      ds(exA.copy(metadata = Map("k" -> "v")), exB),
      ds(exA.copy(metadata = Map("k" -> "v", "j" -> "x")), exB),
      ds(exA),
      ds(exA, exB, exB.copy(id = ExampleId("c")))
    )
    changed.foreach(d => withClue(d.examples)(DatasetVersion.of(d) should not be base))
    changed.map(DatasetVersion.of).distinct should have size changed.size.toLong
  }

  it should "read numbers by value: an Int and a whole Double are one version, 0.1 + 0.2 is not 0.3" in {
    val intInput    = ds(Example[Int, Int](ExampleId("a"), 2, Some(3)))
    val doubleInput = ds(Example[Double, Double](ExampleId("a"), 2.0, Some(3.0)))
    DatasetVersion.of(intInput) shouldBe DatasetVersion.of(doubleInput)

    val sum   = ds(Example[Double, Double](ExampleId("a"), 0.1 + 0.2, None))
    val three = ds(Example[Double, Double](ExampleId("a"), 0.3, None))
    DatasetVersion.of(sum) should not be DatasetVersion.of(three)
  }

  it should "encode typed inputs through their upickle Writer" in {
    final case class Q(text: String, n: Int)
    implicit val qrw: upickle.default.ReadWriter[Q] = upickle.default.macroRW
    val typed                                       = ds(Example[Q, String](ExampleId("a"), Q("hi", 1), Some("ok")))
    val raw = ds(Example[ujson.Value, String](ExampleId("a"), ujson.Obj("n" -> 1, "text" -> "hi"), Some("ok")))
    DatasetVersion.of(typed) shouldBe DatasetVersion.of(raw)
  }

  it should "give an empty dataset the sha-256 of no bytes" in {
    DatasetVersion.of(ds[String, String]()).value shouldBe sha256Hex("")
  }

  it should "order examples with the same id by their line, so the version is still independent of order" in {
    val one = exB.copy(input = ujson.Str("1"))
    val two = exB.copy(input = ujson.Str("2"))
    DatasetVersion.of(ds(one, two)) shouldBe DatasetVersion.of(ds(two, one))
  }

  // RFC 0013 item 3: a Set inside an input or a reference output is written as a sorted array, so the version does
  // not depend on the Set's iteration order. The expected line is written by hand from that rule.
  it should "not depend on the iteration order of a Set inside an input or a reference output" in {
    def ex(in: Set[String], ref: Set[String]) = Example[Set[String], Set[String]](ExampleId("s"), in, Some(ref))
    val expected = """{"id":"s","input":["a","b","c"],"metadata":{},"referenceOutput":["x","y"],"tags":[]}""" + "\n"
    DatasetVersion.of(ds(ex(Set("c", "b", "a"), Set("y", "x")))).value shouldBe sha256Hex(expected)
    DatasetVersion.of(ds(ex(Set("a", "b", "c"), Set("x", "y")))).value shouldBe sha256Hex(expected)
  }
}
