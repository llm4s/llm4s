package org.llm4s.eval

import org.llm4s.eval.dataset.{ Example, ExampleId }
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * The deterministic scorers of slice (c): `containsReference`, `contains`, `regex`, `jsonSchema` and
 * `numericTolerance` (docs/design/llm4s-eval.md, "Scorers"). Expected names and hashes come from the design's naming
 * rule ("Names") and an independent sha-256 (Python's `hashlib`), never from running these scorers.
 */
class ScorersSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val context = CaseContext(ExampleId("a"))

  private def example(reference: Option[String], input: String = "q") =
    Example[String, String](ExampleId("a"), input, reference)

  private def pass(s: Scorer[String, String, String], out: String, ref: Option[String] = None): Option[Boolean] =
    s.score(example(ref), out, context).value.passed

  "Scorers.containsReference" should "pass an output that contains the reference, case and spacing as given" in {
    val s = Scorers.containsReference[String]
    pass(s, "The capital is Paris.", Some("Paris")) shouldBe Some(true)
    pass(s, "The capital is paris.", Some("Paris")) shouldBe Some(false)
    s.score(example(Some("Paris")), "Lyon", context).value.value shouldBe 0.0
  }

  it should "be an error, not a fail, for a case with no reference" in {
    Scorers.containsReference[String].score(example(None), "Paris", context).isLeft shouldBe true
  }

  it should "be named contains_reference, deterministic, version 1" in {
    val s = Scorers.containsReference[String]
    s.name shouldBe "contains_reference"
    s.kind shouldBe ScorerKind.Deterministic
    s.fingerprint shouldBe ScorerFingerprint("contains_reference", "1")
  }

  "Scorers.contains" should "pass an output that contains the needle, whatever the reference" in {
    val s = Scorers.contains[String, String]("refund")
    pass(s, "You get a refund.") shouldBe Some(true)
    pass(s, "You get a Refund.") shouldBe Some(false)
    pass(s, "No.", Some("refund")) shouldBe Some(false)
  }

  // "Names": `Scorers.contains("Refund")` is `contains.refund`; every character outside [a-z0-9_.-] becomes `_`.
  it should "take its name from the needle, lowercased, other characters replaced by _" in {
    Scorers.contains[String, String]("Refund").name shouldBe "contains.refund"
    Scorers.contains[String, String]("Money back!").name shouldBe "contains.money_back_"
    Scorers.contains[String, String]("a.b-c_d").name shouldBe "contains.a.b-c_d"
  }

  // The version carries the needle's hash, so a renamed scorer whose needle changes is a new fingerprint.
  it should "pin the exact needle in its fingerprint's version" in {
    Scorers.contains[String, String]("Refund").fingerprint shouldBe ScorerFingerprint("contains.refund", "1-6b37bd35")
    Scorers.contains[String, String]("Refund").fingerprint should not be
      Scorers.contains[String, String]("refund").fingerprint
    Scorers.contains[String, String]("Refund").named("x").fingerprint shouldBe ScorerFingerprint("x", "1-6b37bd35")
  }

  "Scorers.regex" should "pass an output in which the pattern is found, anchors as written" in {
    val digits = Scorers.regex[String, String]("""\d{3}""")
    pass(digits, "call 555 now") shouldBe Some(true)
    pass(digits, "call now") shouldBe Some(false)
    val whole = Scorers.regex[String, String]("""^\d{3}-\d{4}$""")
    pass(whole, "555-1234") shouldBe Some(true)
    pass(whole, "tel 555-1234") shouldBe Some(false)
  }

  // "Names": a regex is replaced by the first 8 hex digits of its sha-256.
  it should "be named regex.<the first 8 hex digits of the pattern's sha-256>" in {
    val s = Scorers.regex[String, String]("""^\d{3}-\d{4}$""")
    s.name shouldBe "regex.f973fa9a"
    s.fingerprint shouldBe ScorerFingerprint("regex.f973fa9a", "1-f973fa9a")
  }

  it should "be an error on every case for a pattern that does not compile" in {
    val s = Scorers.regex[String, String]("(unclosed")
    val e = s.score(example(None), "x", context).left.value
    e.message should include("(unclosed")
  }

  "Scorers.jsonSchema" should "pass an output whose JSON meets the schema, and fail one that does not, saying why" in {
    val schema = ujson.Obj("type" -> "object", "required" -> ujson.Arr("id"))
    val s      = Scorers.jsonSchema[String, String](schema)
    pass(s, """{"id": 1}""") shouldBe Some(true)
    val missing = s.score(example(None), """{"name": "x"}""", context).value
    missing.passed shouldBe Some(false)
    missing.reason.get should include("id")
    pass(s, """[1, 2]""") shouldBe Some(false)
  }

  it should "read the JSON as llm4s reads a reply, past a Markdown fence, and fail an output with none" in {
    val s = Scorers.jsonSchema[String, String](ujson.Obj("type" -> "object"))
    pass(s, "```json\n{\"id\": 1}\n```") shouldBe Some(true)
    val prose = s.score(example(None), "no JSON here", context).value
    prose.passed shouldBe Some(false)
    prose.reason.get should include("not JSON")
  }

  it should "be named json_schema.<the first 8 hex digits of the canonical schema's sha-256>" in {
    // canonical text {"required":["id"],"type":"object"}, whatever the key order given
    val s = Scorers.jsonSchema[String, String](ujson.Obj("type" -> "object", "required" -> ujson.Arr("id")))
    s.name shouldBe "json_schema.019679b7"
    s.fingerprint shouldBe ScorerFingerprint("json_schema.019679b7", "1-019679b7")
    Scorers.jsonSchema[String, String](ujson.Obj("required" -> ujson.Arr("id"), "type" -> "object")).name shouldBe
      s.name
  }

  "Scorers.numericTolerance" should "pass an output within the tolerance of the reference, ends included" in {
    val s = Scorers.numericTolerance[String](0.5)
    pass(s, "42", Some("42.0")) shouldBe Some(true)
    pass(s, " 42.5 ", Some("42")) shouldBe Some(true)
    pass(s, "41.5", Some("42")) shouldBe Some(true)
    pass(s, "42.51", Some("42")) shouldBe Some(false)
    pass(s, "-1e3", Some("-1000")) shouldBe Some(true)
  }

  it should "fail an output that is not a number, and be an error for a reference that is not one or is absent" in {
    val s    = Scorers.numericTolerance[String](0.5)
    val text = s.score(example(Some("42")), "about 42", context).value
    text.passed shouldBe Some(false)
    text.reason.get should include("not a number")
    s.score(example(Some("forty-two")), "42", context).isLeft shouldBe true
    s.score(example(None), "42", context).isLeft shouldBe true
  }

  it should "fail an output with a huge exponent with a short reason, never the number written out in full" in {
    // `1e999999999` written without an exponent is a billion characters: the reason keeps the scientific form.
    val s    = Scorers.numericTolerance[String](0.5)
    val huge = s.score(example(Some("42")), "1e999999999", context).value
    huge.passed shouldBe Some(false)
    huge.reason.get.length should be < 200
    val tiny = s.score(example(Some("42")), "1e-999999999", context).value
    tiny.passed shouldBe Some(false)
    tiny.reason.get.length should be < 200
  }

  it should "be an error on every case for a tolerance that is negative or not a number" in {
    Scorers.numericTolerance[String](-0.1).score(example(Some("1")), "1", context).isLeft shouldBe true
    Scorers.numericTolerance[String](Double.NaN).score(example(Some("1")), "1", context).isLeft shouldBe true
  }

  it should "be named numeric_tolerance.<the tolerance>, its version pinning it" in {
    val s = Scorers.numericTolerance[String](0.05)
    s.name shouldBe "numeric_tolerance.0.05"
    s.fingerprint shouldBe ScorerFingerprint("numeric_tolerance.0.05", "1-0602d7c8")
  }

  "Every deterministic scorer" should "keep its kind, and its version when renamed" in {
    val all: Seq[Scorer[String, String, String]] = Seq(
      Scorers.containsReference[String],
      Scorers.contains[String, String]("x"),
      Scorers.regex[String, String]("x"),
      Scorers.jsonSchema[String, String](ujson.Obj()),
      Scorers.numericTolerance[String](1.0)
    )
    all.foreach { s =>
      s.kind shouldBe ScorerKind.Deterministic
      val renamed = s.named("renamed")
      renamed.name shouldBe "renamed"
      renamed.fingerprint shouldBe s.fingerprint.withName("renamed")
      renamed.fingerprint.judge shouldBe None
    }
    all.map(_.name).foreach(n => n should fullyMatch.regex("[a-z0-9_.-]+"))
  }
}
