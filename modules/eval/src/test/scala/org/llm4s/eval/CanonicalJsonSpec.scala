package org.llm4s.eval

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * The canonical JSON encoding of docs/design/llm4s-eval.md ("Canonical form"): object keys sorted, no whitespace,
 * strings with JSON's minimal escaping, integral numbers without a fraction and other numbers in the shortest
 * decimal form that reads back to the same `Double`.
 */
class CanonicalJsonSpec extends AnyFlatSpec with Matchers {

  "CanonicalJson.write" should "sort object keys at every depth and add no whitespace" in {
    val v = ujson.Obj(
      "b" -> ujson.Arr(ujson.Obj("z" -> 1, "y" -> 2)),
      "a" -> ujson.Obj("d" -> ujson.Null, "c" -> true)
    )
    CanonicalJson.write(v) shouldBe """{"a":{"c":true,"d":null},"b":[{"y":2,"z":1}]}"""
  }

  it should "give the same text for objects that differ only in key order" in {
    val one = ujson.Obj("x" -> 1, "y" -> ujson.Obj("p" -> "q", "o" -> "n"))
    val two = ujson.Obj("y" -> ujson.Obj("o" -> "n", "p" -> "q"), "x" -> 1)
    CanonicalJson.write(one) shouldBe CanonicalJson.write(two)
  }

  it should "keep array order" in {
    CanonicalJson.write(ujson.Arr(3, 1, 2)) shouldBe "[3,1,2]"
  }

  it should "write an integral number without a fraction" in {
    CanonicalJson.write(ujson.Num(2.0)) shouldBe "2"
    CanonicalJson.write(ujson.Num(-17.0)) shouldBe "-17"
    CanonicalJson.write(ujson.Num(0.0)) shouldBe "0"
    CanonicalJson.write(ujson.Num(1e20)) shouldBe "100000000000000000000"
  }

  it should "write other numbers in the shortest form that reads back to the same Double" in {
    CanonicalJson.write(ujson.Num(0.1)) shouldBe "0.1"
    CanonicalJson.write(ujson.Num(-2.5)) shouldBe "-2.5"
    // 0.1 + 0.2 is not 0.3 as a Double, so it is not rounded to it
    CanonicalJson.write(ujson.Num(0.1 + 0.2)) shouldBe "0.30000000000000004"
    for (d <- Seq(1e-7, 1.5e-300, 1e21, 6.02214076e23, Double.MinPositiveValue, Double.MaxValue, 123.456)) {
      val text = CanonicalJson.write(ujson.Num(d))
      withClue(text) {
        java.lang.Double.parseDouble(text) shouldBe d
        ujson.read(text).num shouldBe d
        (text should not).include(".0E")
      }
    }
  }

  it should "escape only the quote, the backslash and control characters" in {
    CanonicalJson.write(ujson.Str("a\"b\\c")) shouldBe "\"a\\\"b\\\\c\""
    CanonicalJson.write(ujson.Str("l1\nl2\tt\r\b\f")) shouldBe "\"l1\\nl2\\tt\\r\\b\\f\""
    CanonicalJson.write(ujson.Str("\u0001\u001f")) shouldBe "\"\\u0001\\u001f\""
    CanonicalJson.write(ujson.Str("é/ü   日本")) shouldBe "\"é/ü   日本\""
  }

  // A lone surrogate has no UTF-8 encoding: written raw, `getBytes(UTF_8)` turns it into '?', so two different strings
  // would hash alike. Escaped, the text stays ASCII there and reads back as the same string. The assertions compare
  // UTF-16 code units in hex, so a failure message holds no lone surrogate (sbt's JUnit XML report cannot write one).
  private def units(s: String): String = s.map(c => f"${c.toInt}%04x").mkString(" ")

  it should "escape a lone surrogate as \\uXXXX and keep a surrogate pair as it is" in {
    units(CanonicalJson.write(ujson.Str("a\uD800b"))) shouldBe units("\"a\\ud800b\"")
    units(CanonicalJson.write(ujson.Str("\uDC00"))) shouldBe units("\"\\udc00\"")
    units(CanonicalJson.write(ujson.Str("x\uD83D"))) shouldBe units("\"x\\ud83d\"")
    units(CanonicalJson.write(ujson.Str("\uD83D\uDE00"))) shouldBe units("\"\uD83D\uDE00\"")
    units(CanonicalJson.write(ujson.Str("\uDE00\uD83D"))) shouldBe units("\"\\ude00\\ud83d\"")
    units(ujson.read(CanonicalJson.write(ujson.Str("a\uD800b"))).str) shouldBe units("a\uD800b")
  }

  it should "write what ujson reads back as the same value" in {
    val v = ujson.Obj(
      "s"   -> "quote \" back \\ nl \n ctl \u0002 é",
      "n"   -> ujson.Arr(1, 0.5, -3, 1e-9),
      "nil" -> ujson.Null,
      "t"   -> true,
      "f"   -> false,
      "o"   -> ujson.Obj()
    )
    ujson.read(CanonicalJson.write(v)) shouldBe v
  }
}
