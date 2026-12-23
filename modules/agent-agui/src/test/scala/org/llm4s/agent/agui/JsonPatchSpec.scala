package org.llm4s.agent.agui

import org.scalacheck.Gen
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks

/**
 * Slice U3 of #2451: [[JsonPatch.diff]], the RFC 6902 patch a `STATE_DELTA` carries (design, decision 5: `add`,
 * `remove` and `replace` only). Every patch is applied with [[Rfc6902]], an applier written from the RFCs for these
 * tests, never with the code under test. The expected pointers come from RFC 6901 section 3 (`~` as `~0`, `/` as
 * `~1`), and the property is the one the U3 row names: the diff applied to its input gives its target.
 */
class JsonPatchSpec extends AnyFlatSpec with Matchers with ScalaCheckPropertyChecks:

  private def applied(from: ujson.Value, to: ujson.Value): ujson.Value =
    val patch = JsonPatch.diff(from, to)
    patch.map(_("op").str).toSet.subsetOf(Set("add", "remove", "replace")) shouldBe true
    Rfc6902(patch, from).fold(e => fail(s"$e; patch ${ujson.write(ujson.Arr.from(patch))}"), identity)

  "JsonPatch.diff" should "be empty for equal values, an object's key order aside" in {
    JsonPatch.diff(ujson.Obj("a" -> 1, "b" -> ujson.Arr(1, 2)), ujson.Obj("b" -> ujson.Arr(1, 2), "a" -> 1)) shouldBe
      empty
    JsonPatch.diff(ujson.Null, ujson.Null) shouldBe empty
    JsonPatch.diff(ujson.Num(1), ujson.Num(1.0)) shouldBe empty
  }

  it should "add, remove and replace an object's members at their pointers" in {
    JsonPatch.diff(ujson.Obj(), ujson.Obj("a" -> 1)) shouldBe Vector(
      ujson.Obj("op" -> "add", "path" -> "/a", "value" -> 1)
    )
    JsonPatch.diff(ujson.Obj("a" -> 1), ujson.Obj()) shouldBe Vector(ujson.Obj("op" -> "remove", "path" -> "/a"))
    JsonPatch.diff(ujson.Obj("a" -> ujson.Obj("b" -> 1)), ujson.Obj("a" -> ujson.Obj("b" -> 2))) shouldBe
      Vector(ujson.Obj("op" -> "replace", "path" -> "/a/b", "value" -> 2))
    JsonPatch.diff(ujson.Obj("a" -> 1), ujson.Obj("a" -> ujson.Null)) shouldBe
      Vector(ujson.Obj("op" -> "replace", "path" -> "/a", "value" -> ujson.Null))
  }

  it should "escape ~ as ~0 and / as ~1 in a pointer (RFC 6901 section 3), ~ first" in {
    def addPath(key: String) = JsonPatch.diff(ujson.Obj(), ujson.Obj(key -> 1)).map(_("path").str)
    addPath("a/b") shouldBe Vector("/a~1b")
    addPath("m~n") shouldBe Vector("/m~0n")
    addPath("~1") shouldBe Vector("/~01")
    addPath("/~") shouldBe Vector("/~1~0")
    addPath("") shouldBe Vector("/")
    addPath(" ") shouldBe Vector("/ ")
    addPath("c%d") shouldBe Vector("/c%d")
    JsonPatch.pointer(Vector("a/b", "0", "~")) shouldBe "/a~1b/0/~0"
    JsonPatch.pointer(Vector.empty) shouldBe ""
  }

  it should "patch arrays by index: appended elements added in order, trailing ones removed from the end" in {
    JsonPatch.diff(ujson.Arr(1), ujson.Arr(1, 2, 3)) shouldBe Vector(
      ujson.Obj("op" -> "add", "path" -> "/1", "value" -> 2),
      ujson.Obj("op" -> "add", "path" -> "/2", "value" -> 3)
    )
    // removing /1 first would shift 3 to /1, and /2 would then not exist (RFC 6902 section 4.2)
    JsonPatch.diff(ujson.Arr(1, 2, 3), ujson.Arr(1)) shouldBe Vector(
      ujson.Obj("op" -> "remove", "path" -> "/2"),
      ujson.Obj("op" -> "remove", "path" -> "/1")
    )
    JsonPatch.diff(ujson.Arr(1, 2), ujson.Arr(1, 5)) shouldBe
      Vector(ujson.Obj("op" -> "replace", "path" -> "/1", "value" -> 5))
    applied(ujson.Arr(ujson.Obj("k" -> 1), 2, 3), ujson.Arr(ujson.Obj("k" -> 2))) shouldBe ujson.Arr(
      ujson.Obj("k" -> 2)
    )
  }

  it should "replace the whole document at the empty pointer when the root's kind changes" in {
    JsonPatch.diff(ujson.Num(1), ujson.Str("x")) shouldBe
      Vector(ujson.Obj("op" -> "replace", "path" -> "", "value" -> "x"))
    JsonPatch.diff(ujson.Obj("a" -> 1), ujson.Arr(1)) shouldBe
      Vector(ujson.Obj("op" -> "replace", "path" -> "", "value" -> ujson.Arr(1)))
  }

  it should "never share structure with its inputs: changing the target later leaves the patch as it was" in {
    val to    = ujson.Obj("a" -> ujson.Obj("b" -> 1))
    val patch = JsonPatch.diff(ujson.Obj(), to)
    to("a")("b") = 2
    patch shouldBe Vector(ujson.Obj("op" -> "add", "path" -> "/a", "value" -> ujson.Obj("b" -> 1)))
  }

  // ---- the property: apply(diff(a, b), a) == b over random JSON

  /** Keys that need escaping or look like array indexes or pointers. */
  private def keyGen: Gen[String] =
    Gen.oneOf("a", "b", "", "/", "~", "~0", "~1", "a/b", "m~n", "0", "-", "01", " ", "é", "/~1/")

  private def scalar: Gen[ujson.Value] = Gen.oneOf(
    Gen.const(ujson.Null),
    Gen.oneOf(true, false).map(ujson.Bool(_)),
    Gen.choose(-1000, 1000).map(i => ujson.Num(i.toDouble)),
    Gen.choose(-1e6, 1e6).map(ujson.Num(_)),
    Gen.oneOf("", "x", "y/z", "~", "line\nbreak").map(ujson.Str(_))
  )

  private def json(depth: Int): Gen[ujson.Value] =
    if depth <= 0 then scalar
    else
      Gen.frequency(
        2 -> scalar,
        2 -> Gen.choose(0, 4).flatMap(n => Gen.listOfN(n, json(depth - 1))).map(vs => ujson.Arr(vs*)),
        3 -> Gen
          .choose(0, 4)
          .flatMap(n => Gen.listOfN(n, Gen.zip(keyGen, json(depth - 1))))
          .map(kvs => ujson.Obj.from(kvs))
      )

  /** `v` with a few random edits, so most pairs share structure and the diff recurses. */
  private def edited(v: ujson.Value, depth: Int): Gen[ujson.Value] =
    v match
      case o: ujson.Obj if depth > 0 =>
        val kept =
          Gen.sequence[Vector[Option[(String, ujson.Value)]], Option[(String, ujson.Value)]](o.value.toVector.map {
            (k, x) =>
              Gen.frequency(
                6 -> edited(x, depth - 1).map(e => Some(k -> e)),
                1 -> Gen.const(None),
                1 -> json(2).map(n => Some(k -> n))
              )
          })
        for
          ks    <- kept
          added <- Gen.choose(0, 2).flatMap(n => Gen.listOfN(n, Gen.zip(keyGen, json(2))))
        yield ujson.Obj.from(ks.flatten ++ added)
      case a: ujson.Arr if depth > 0 =>
        for
          es   <- Gen.sequence[Vector[ujson.Value], ujson.Value](a.value.toVector.map(edited(_, depth - 1)))
          n    <- Gen.choose(0, es.size)
          more <- Gen.choose(0, 3).flatMap(k => Gen.listOfN(k, json(2)))
          cut  <- Gen.oneOf(true, false)
        yield ujson.Arr.from(if cut then es.take(n) else es ++ more)
      case other => Gen.frequency(3 -> Gen.const(other), 1 -> json(2))

  private def pairs: Gen[(ujson.Value, ujson.Value)] =
    Gen.frequency(
      1 -> Gen.zip(json(4), json(4)),
      3 -> json(4).flatMap(a => edited(a, 4).map(b => a -> b))
    )

  it should "give a patch that, applied to its input, gives its target, for random JSON" in {
    forAll(pairs, minSuccessful(1000)) { (a, b) =>
      val before = ujson.copy(a)
      applied(a, b) shouldBe b
      a shouldBe before
      JsonPatch.diff(a, a) shouldBe empty
    }
  }
