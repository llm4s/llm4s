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

  // RFC 0013 item 3 and the design's "Canonical form": a `Set` is written as a sorted array. The order is the
  // elements' canonical text, by `String.compareTo`; these expected texts are written by hand from that rule.
  "CanonicalJson.writeJs" should "write a Set as an array sorted by its elements' canonical text" in {
    CanonicalJson.write(CanonicalJson.writeJs(Set("b", "a", "c"))) shouldBe """["a","b","c"]"""
    CanonicalJson.write(CanonicalJson.writeJs(Set(10, 9, 2))) shouldBe "[10,2,9]"
  }

  it should "give one text for equal Sets built in different orders, at any depth" in {
    import CanonicalJsonSpec.Labelled
    val one  = Labelled("x", Set("b", "a"), Some(Set(3, 1)), List(Set("q", "p")), Map("k" -> Set("z", "y")))
    val two  = Labelled("x", Set("a", "b"), Some(Set(1, 3)), List(Set("p", "q")), Map("k" -> Set("y", "z")))
    val text = CanonicalJson.write(CanonicalJson.writeJs(one))
    text shouldBe CanonicalJson.write(CanonicalJson.writeJs(two))
    text shouldBe """{"labels":["a","b"],"lists":[["p","q"]],"name":"x","ranks":[1,3],"tagged":{"k":["y","z"]}}"""
  }

  it should "sort a Set of more than four elements, which a HashSet iterates in hash order" in {
    val letters = ('a' to 'k').map(_.toString)
    CanonicalJson.write(CanonicalJson.writeJs(letters.reverse.toSet)) shouldBe letters
      .map(l => s""""$l"""")
      .mkString("[", ",", "]")
  }

  it should "sort a Map with keys that are not strings, which upickle writes as an array of pairs" in {
    CanonicalJson.write(CanonicalJson.writeJs(Map(2 -> "b", 1 -> "a"))) shouldBe
      CanonicalJson.write(CanonicalJson.writeJs(Map(1 -> "a", 2 -> "b")))
  }

  // upickle writes the key of a Map whose keys are tuples or case classes as JSON, so the map as [key, value] pairs.
  it should "sort a Map with tuple or case-class keys, which upickle writes as an array of pairs" in {
    import CanonicalJsonSpec.Point
    val tuples = CanonicalJson.write(CanonicalJson.writeJs(Map((2, 2) -> "b", (1, 1) -> "a")))
    tuples shouldBe CanonicalJson.write(CanonicalJson.writeJs(Map((1, 1) -> "a", (2, 2) -> "b")))
    upickle.default.writeJs(Map((2, 2) -> "b", (1, 1) -> "a")) shouldBe a[ujson.Arr]
    val points = CanonicalJson.write(CanonicalJson.writeJs(Map(Point(2) -> Set("b", "a"), Point(1) -> Set("d", "c"))))
    points shouldBe CanonicalJson.write(
      CanonicalJson.writeJs(Map(Point(1) -> Set("c", "d"), Point(2) -> Set("a", "b")))
    )
    (points should not).include("""["b","a"]""")
  }

  // upickle writes Some(x) as x, so a one-element collection inside an Option is that collection's own array.
  it should "sort a Set inside an Option of a one-element collection, at the top and in a field" in {
    import CanonicalJsonSpec.Nested
    val one = CanonicalJson.write(CanonicalJson.writeJs(Option(List(Set("b", "a")))))
    one shouldBe CanonicalJson.write(CanonicalJson.writeJs(Option(List(Set("a", "b")))))
    one shouldBe """[["a","b"]]"""
    val field = CanonicalJson.write(CanonicalJson.writeJs(Nested(Some(List(Set("b", "a"))))))
    field shouldBe CanonicalJson.write(CanonicalJson.writeJs(Nested(Some(List(Set("a", "b"))))))
    field shouldBe """{"xs":[["a","b"]]}"""
  }

  // upickle writes a plain Some(x) as x but an Option directly inside an Option as a one-element array (`[x]`, and
  // Some(None) as `[]`), so Some(None) and None stay apart; the Set inside must be sorted at either depth.
  it should "sort a Set inside a doubly or triply nested Option, at the top and in a field" in {
    import CanonicalJsonSpec.DeepOption
    def text[A: upickle.default.Writer](a: A): String = CanonicalJson.write(CanonicalJson.writeJs(a))
    val twice                                         = text(Some(Some(Set("b", "a"))))
    twice shouldBe text(Some(Some(Set("a", "b"))))
    (twice should not).include("""["b","a"]""")
    val thrice = text(Some(Some(Some(Set("b", "a")))))
    thrice shouldBe text(Some(Some(Some(Set("a", "b")))))
    (thrice should not).include("""["b","a"]""")
    val field = text(DeepOption(Some(Some(Set("b", "a")))))
    field shouldBe text(DeepOption(Some(Some(Set("a", "b")))))
    (field should not).include("""["b","a"]""")
    val five = text(Some(Some(Set("e", "d", "c", "b", "a"))))
    five shouldBe text(Some(Some(Set("a", "b", "c", "d", "e"))))
    five should include(""""a","b","c","d","e"""")
  }

  it should "keep Some(None) and None apart, and a Some of a one-element Set as it is" in {
    def text[A: upickle.default.Writer](a: A): String = CanonicalJson.write(CanonicalJson.writeJs(a))
    text[Option[Option[Int]]](Some(None)) should not be text[Option[Option[Int]]](None)
    text[Option[Option[Set[String]]]](Some(Some(Set("a")))) shouldBe text[Option[Option[Set[String]]]](
      Some(Some(Set("a")))
    )
    text(Some(Set("b", "a"))) shouldBe """["a","b"]"""
  }

  it should "sort a Set inside a Left or a Right" in {
    val right = CanonicalJson.write(CanonicalJson.writeJs[Either[Int, Set[String]]](Right(Set("b", "a"))))
    right shouldBe CanonicalJson.write(CanonicalJson.writeJs[Either[Int, Set[String]]](Right(Set("a", "b"))))
    (right should not).include("""["b","a"]""")
    val left = CanonicalJson.write(CanonicalJson.writeJs[Either[Set[String], Int]](Left(Set("b", "a"))))
    left shouldBe CanonicalJson.write(CanonicalJson.writeJs[Either[Set[String], Int]](Left(Set("a", "b"))))
    (left should not).include("""["b","a"]""")
  }

  it should "keep a List's and a Vector's order" in {
    CanonicalJson.write(CanonicalJson.writeJs(List("b", "a"))) shouldBe """["b","a"]"""
    CanonicalJson.write(CanonicalJson.writeJs(Vector(3, 1, 2))) shouldBe "[3,1,2]"
  }
}

object CanonicalJsonSpec {
  final case class Labelled(
    name: String,
    labels: Set[String],
    ranks: Option[Set[Int]],
    lists: List[Set[String]],
    tagged: Map[String, Set[String]]
  ) derives upickle.default.ReadWriter

  final case class Point(x: Int) derives upickle.default.ReadWriter

  final case class Nested(xs: Option[List[Set[String]]]) derives upickle.default.ReadWriter

  final case class DeepOption(xs: Option[Option[Set[String]]]) derives upickle.default.ReadWriter
}
