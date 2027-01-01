package org.llm4s.util

import org.llm4s.security.{ KnownSecrets, Secret }
import org.scalacheck.Gen
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks

/** Layer B1 (#1965): the value under every sensitive key of a JSON document is masked, and the shape is kept. */
class StructuredRedactionSpec extends AnyFlatSpec with Matchers with ScalaCheckPropertyChecks {

  private lazy val R = Redaction.RedactionPlaceholder

  implicit override val generatorDrivenConfig: PropertyCheckConfiguration =
    PropertyCheckConfiguration(minSuccessful = 300)

  private lazy val sensitiveKeys = Seq(
    "api_key",
    "apiKey",
    "x-api-key",
    "password",
    "db_password",
    "client_secret",
    "access_token",
    "refresh_token",
    "Authorization",
    "Proxy-Authorization",
    "cookie",
    "Set-Cookie",
    "token",
    "assertion",
    "subject_token",
    "private_key",
    "api_keys",
    "secrets",
    "credentials"
  )
  private lazy val plainKeys = Seq("model", "name", "max_tokens", "next_page_token", "code", "message", "n", "items")

  /** A secret that no pattern of the text layer would recognise on its own: only its key marks it. */
  private lazy val genSecret: Gen[String] =
    for {
      n    <- Gen.choose(1, 4)
      body <- Gen.listOfN(n, Gen.oneOf("QZ", "xq", "Wv", "9k", "pL", "'", "\"", "\\", "\n", " ", ",", "}", "&", "é"))
    } yield "S3CRET" + body.mkString + "Q9"

  private lazy val genPlain: Gen[ujson.Value] = Gen.oneOf(
    Gen.alphaStr.map(s => ujson.Str(s.take(12))),
    Gen.choose(-1000, 1000).map(n => ujson.Num(n.toDouble)),
    Gen.oneOf(ujson.True, ujson.False, ujson.Null)
  )

  /** A JSON document holding planted secrets under sensitive keys, at any depth, and plain values elsewhere. */
  private def genDoc(depth: Int): Gen[ujson.Value] =
    if (depth <= 0) genPlain
    else
      Gen.frequency(
        2 -> genPlain,
        3 -> Gen.choose(0, 4).flatMap(n => Gen.listOfN(n, genEntry(depth - 1)).map(fs => ujson.Obj.from(fs))),
        1 -> Gen.choose(0, 3).flatMap(n => Gen.listOfN(n, genDoc(depth - 1)).map(vs => ujson.Arr.from(vs)))
      )

  private def genEntry(depth: Int): Gen[(String, ujson.Value)] =
    Gen.frequency(
      2 -> (for {
        k <- Gen.oneOf(plainKeys)
        v <- genDoc(depth)
      } yield k -> v),
      1 -> (for {
        k <- Gen.oneOf(sensitiveKeys)
        v <- genSecretValue(depth)
      } yield k -> v)
    )

  private def genSecretValue(depth: Int): Gen[ujson.Value] =
    Gen.frequency(
      4 -> genSecret.map(ujson.Str(_)),
      1 -> Gen.choose(100000, 999999).map(n => ujson.Num(n.toDouble)),
      1 -> Gen.listOfN(2, genSecret).map(ss => ujson.Arr.from(ss.map(ujson.Str(_)))),
      1 -> (for {
        s <- genSecret
        d <- genDoc(math.max(depth - 1, 0))
      } yield ujson.Obj("value" -> s, "more" -> d))
    )

  private lazy val genRoot: Gen[ujson.Value] =
    Gen.choose(1, 4).flatMap(d => Gen.nonEmptyListOf(genEntry(d)).map(fs => ujson.Obj.from(fs)))

  /** Every leaf under a sensitive key, as written. */
  private def plantedLeaves(v: ujson.Value, under: Boolean): Seq[String] = v match {
    case ujson.Obj(fs) => fs.toSeq.flatMap((k, c) => plantedLeaves(c, under || Redaction.isCredentialName(k)))
    case ujson.Arr(xs) => xs.toSeq.flatMap(plantedLeaves(_, under))
    case ujson.Str(s) if under && s.startsWith("S3CRET") => Seq(s)
    case ujson.Num(n) if under && n >= 100000            => Seq(n.toLong.toString)
    case _                                               => Seq.empty
  }

  /** The same tree with every leaf erased: keys, array lengths and container kinds. */
  private def shape(v: ujson.Value): ujson.Value = v match {
    case ujson.Obj(fs) => ujson.Obj.from(fs.map((k, c) => k -> shape(c)))
    case ujson.Arr(xs) => ujson.Arr.from(xs.map(shape))
    case _             => ujson.Null
  }

  private def leaves(v: ujson.Value, under: Boolean): Seq[String] = v match {
    case ujson.Obj(fs) => fs.toSeq.flatMap((k, c) => leaves(c, under || Redaction.isCredentialName(k)))
    case ujson.Arr(xs) => xs.toSeq.flatMap(leaves(_, under))
    case ujson.Str(s) if under && s.nonEmpty => Seq(s)
    case ujson.Num(n) if under               => Seq(n.toString)
    case _                                   => Seq.empty
  }

  "Redaction.redact(text)" should "mask every value under a sensitive key of JSON text, keeping it valid and its shape" in {
    forAll(genRoot, Gen.oneOf(-1, 0, 2)) { (doc, indent) =>
      val text = ujson.write(doc, indent = indent)
      val out  = Redaction.redact(text)
      val read = ujson.read(out)
      shape(read) shouldBe shape(doc)
      plantedLeaves(doc, under = false).foreach(secret =>
        (out should not).include(ujson.write(ujson.Str(secret)).drop(1).dropRight(1))
      )
      all(leaves(read, under = false)) shouldBe R
    }
  }

  "Redaction.redact(json)" should "mask every value under a sensitive key of a JSON value, keeping its shape" in {
    forAll(genRoot) { doc =>
      val before = ujson.write(doc)
      val out    = Redaction.redact(doc)
      ujson.write(doc) shouldBe before // the input is not changed
      shape(out) shouldBe shape(doc)
      plantedLeaves(doc, under = false).foreach(secret =>
        (ujson.write(out) should not).include(ujson.write(ujson.Str(secret)).drop(1).dropRight(1))
      )
      all(leaves(out, under = false)) shouldBe R
    }
  }

  it should "agree with the text form" in {
    forAll(genRoot)(doc => ujson.read(Redaction.redact(ujson.write(doc))) shouldBe Redaction.redact(doc))
  }

  private def keyCount(v: ujson.Value): Int = v match {
    case ujson.Obj(fs) => fs.size + fs.values.map(keyCount).sum
    case ujson.Arr(xs) => xs.map(keyCount).sum
    case _             => 0
  }

  /** Objects whose keys may be secrets, echoes of a masked value, or the placeholder itself. */
  private lazy val genCollidingDoc: Gen[ujson.Value] =
    for {
      secret <- Gen.oneOf("abcdefgh", "Zq9xQ123", "sk-abcdefghijklmnopqrstuvwx")
      keys   <- Gen.listOfN(4, Gen.oneOf(secret, R, s"$R#2", "n", "api_key", "sk-zyxwvutsrqponmlkjihgfedc"))
    } yield ujson.Obj.from(
      ("password" -> ujson.Str(secret)) +: keys.distinct.zipWithIndex.map((k, i) => k -> ujson.Num(i))
    )

  "Redaction.redact(text)" should "write every key once, keeping as many keys as the input, as the tree path does (#3429 review)" in {
    forAll(genCollidingDoc) { doc =>
      val text = Redaction.redact(ujson.write(doc))
      val read = ujson.read(text)
      keyCount(read) shouldBe keyCount(doc)
      read shouldBe Redaction.redact(doc)
    }
    val out = ujson.read(Redaction.redact("""{"password":"abcdefgh","abcdefgh":1,"[REDACTED]":2}"""))
    out.obj.keys.toSeq shouldBe Seq("password", R, s"$R#2")
  }

  /** A document whose nested JSON holds a secret under a key, and a masked value that echoes one of its words. */
  private lazy val genEchoDoc: Gen[(ujson.Value, ujson.Value)] =
    for {
      key  <- Gen.oneOf("password", "api_key", "token", "client_secret")
      echo <- Gen.oneOf(key, "body", "opaqueValue", "\"password\"", "password\":", "message", "zzzzzzzz")
    } yield {
      val inner = ujson.Obj(key -> "opaqueValue77", "note" -> s"see $key=opaqueValue77 here").render()
      val base  = ujson.Obj("body" -> inner, "message" -> "body ok")
      (base, ujson.Obj.from(("password" -> ujson.Str(echo)) +: base.obj.toSeq))
    }

  "Redaction.redact" should "never mask less for a masked value that a document echoes (#3429 review)" in {
    forAll(genEchoDoc) { case (without, withEcho) =>
      Seq(
        Redaction.redact(ujson.write(without)) -> Redaction.redact(ujson.write(withEcho)),
        ujson.write(Redaction.redact(without)) -> ujson.write(Redaction.redact(withEcho))
      ).foreach { (a, b) =>
        (a should not).include("opaqueValue77")
        withClue(b)((b should not).include("opaqueValue77"))
      }
    }
    val codex = Redaction.redact("""{"password":"password","body":"{\"password\":\"opaqueValue77\"}"}""")
    (codex should not).include("opaqueValue77")
  }

  "Redaction.redact(text)" should "keep the layout and spelling of what it does not mask" in {
    val text =
      "{\n  \"model\": \"gpt\",\n  \"n\": 12345678901234567890,\n  \"api_key\": \"S3CRETQZ\",\n  \"e\": \"caf\\u00e9\"\n}"
    Redaction.redact(text) shouldBe
      s"{\n  \"model\": \"gpt\",\n  \"n\": 12345678901234567890,\n  \"api_key\": \"$R\",\n  \"e\": \"caf\\u00e9\"\n}"
  }

  it should "mask a subtree leaf by leaf, keeping empty strings, booleans and null" in {
    Redaction.redact(
      """{"credentials": {"user": "bob", "pin": 1234, "on": true, "x": null, "e": "", "l": ["a", 2]}}"""
    ) shouldBe
      s"""{"credentials": {"user": "$R", "pin": "$R", "on": true, "x": null, "e": "", "l": ["$R", "$R"]}}"""
  }

  it should "read JSON inside a JSON string as JSON" in {
    Redaction.redact("""{"body":"{\"password\":\"hunter2\",\"n\":1}"}""") shouldBe
      s"""{"body":"{\\"password\\":\\"$R\\",\\"n\\":1}"}"""
  }

  it should "still redact free text inside a string leaf" in {
    (Redaction.redact("""{"error": {"message": "bad header Authorization: Bearer abcdefghijklmnop"}}""") should not)
      .include("abcdefghijklmnop")
  }

  it should "not mask fields whose names only look like credentials" in {
    val text = """{"max_tokens": 10, "next_page_token": "p2", "code": 401, "prompt_tokens": 5}"""
    Redaction.redact(text) shouldBe text
  }

  it should "fall back to the text layer for JSON that does not parse" in {
    (Redaction.redact("""{"api_key": "S3CRETQZ9" """) should not).include("S3CRETQZ9")
  }

  "Redaction.redact(json)" should "remove a registered numeric secret wherever it stands (layer A)" in KnownSecrets
    .isolated {
      Secret("12345678")
      val out = Redaction.redact(ujson.Obj("pin" -> 12345678, "list" -> ujson.Arr(12345678, 7), "s" -> "x 12345678 y"))
      (ujson.write(out) should not).include("12345678")
      out("pin") shouldBe ujson.Str(R)
      out("list")(1) shouldBe ujson.Num(7)
    }

  it should "run layer A and the detectors over keys, keeping every entry when two keys mask alike" in KnownSecrets
    .isolated {
      Secret("registered-key-0001")
      val key = "sk-abcdefghijklmnopqrstuvwx"
      val out = Redaction.redact(
        ujson.Obj(key -> "ok", "sk-zyxwvutsrqponmlkjihgfedc" -> "two", "registered-key-0001" -> "three", "n" -> 1)
      )
      val rendered = ujson.write(out)
      (rendered should not).include("abcdefghijklmnop")
      (rendered should not).include("zyxwvutsrqponmlk")
      (rendered should not).include("registered-key-0001")
      (out.obj.values.toSeq.map(ujson.write(_)) should contain).allOf("\"ok\"", "\"two\"", "\"three\"", "1")
      ujson.read(rendered).obj.size shouldBe 4
    }

  it should "give every string it emits at least what the text path gives the rendered value" in KnownSecrets.isolated {
    Secret("known-credential-42")
    val doc = ujson.Obj(
      "msg" -> "Authorization: Bearer abcdefghijklmnop and sk-abcdefghijklmnopqrstuvwx",
      "AIzaSyA1234567890abcdefghijklmnopqrstuv" -> "k",
      "nested"                                  -> ujson.Obj("e" -> "url https://u:known-credential-42@h/x"),
      "jwt"                                     -> "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.c2lnbmF0dXJl"
    )
    val tree = ujson.write(Redaction.redact(doc))
    val text = Redaction.redact(ujson.write(doc))
    Seq("abcdefghijklmnop", "abcdefghijklmnopqrstuvwx", "AIzaSyA1234567890", "known-credential-42", "c2lnbmF0dXJl")
      .foreach(probe => if (!text.contains(probe)) withClue(probe)((tree should not).include(probe)))
  }

  "StructuredRedaction.redactHeaders" should "mask credential-named headers only" in {
    StructuredRedaction.redactHeaders(
      Map(
        "Authorization" -> "Bearer x",
        "X-Api-Keys"    -> "a,b",
        "Private-Token" -> "t",
        "Cookie"        -> "s=1",
        "Accept"        -> "text/plain"
      )
    ) shouldBe Map(
      "Authorization" -> R,
      "X-Api-Keys"    -> R,
      "Private-Token" -> R,
      "Cookie"        -> R,
      "Accept"        -> "text/plain"
    )
  }

  "StructuredRedaction.redactUrl" should "mask userinfo, query and fragment" in {
    StructuredRedaction.redactUrl(
      "https://u:p@h.test:8443/v1?key=abc#frag"
    ) shouldBe "https://***@h.test:8443/v1?***#***"
    StructuredRedaction.redactUrl("not a url") shouldBe "***"
  }
}
