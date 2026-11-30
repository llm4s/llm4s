package org.llm4s.util

import org.scalacheck.{ Gen, Shrink }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks

import scala.util.Try

/**
 * Layer B2's contract (#1965), one property per clause, over generated text: a sensitive key's value in the shapes a
 * credential reaches a log in, carried raw or inside one to four levels of escaped strings, among prose with
 * apostrophes, stray quotes and mentions of keys. The generators are salvaged from #1959's `RedactionPropertySpec`,
 * cut to what the contract promises.
 */
class TextRedactionSpec extends AnyFlatSpec with Matchers with ScalaCheckPropertyChecks {

  implicit override val generatorDrivenConfig: PropertyCheckConfiguration =
    PropertyCheckConfiguration(minSuccessful = 1500)

  // Shrinking cuts a document anywhere, into text no generator writes: a failure is reported as generated.
  implicit val noShrink: Shrink[String] = Shrink.shrinkAny

  private lazy val R = Redaction.RedactionPlaceholder

  private lazy val sensitiveKeys = Seq(
    "password",
    "api_key",
    "apiKey",
    "token",
    "client_secret",
    "access_token",
    "x-api-key",
    "Authorization",
    "passwd",
    "refresh_token",
    "db_password",
    "api_keys",
    "secrets",
    "credentials",
    "private_key",
    "client_assertion",
    "assertion",
    "Proxy-Authorization",
    "Cookie",
    "Set-Cookie"
  )

  /** A value no detector recognises, so only its key can mask it; with the characters a value may hold around it. */
  private def genValue(marker: String): Gen[String] =
    Gen.oneOf(marker, s"q_$marker", s"$marker-9", s"a.$marker", s"it's $marker", s"$marker q", s"p/$marker")

  private def pyRepr(s: String): String = {
    val q = if (s.contains('\'') && !s.contains('"')) '"' else '\''
    q.toString + s.flatMap {
      case '\\'        => "\\\\"
      case c if c == q => "\\" + c
      case '\n'        => "\\n"
      case c           => c.toString
    } + q
  }

  private def json(s: String): String = ujson.Str(s).render()

  /** One value under a sensitive key, in a shape clause 1 reads: key, optional closing quote, blanks, `:` or `=`. */
  private def genField(marker: String): Gen[String] =
    for {
      key   <- Gen.oneOf(sensitiveKeys)
      value <- genValue(marker)
      blank <- Gen.oneOf("", " ", "\t", "  ")
      shape <- Gen.oneOf[String](
        s"""{"$key"$blank:$blank${json(value)}, "n": 1}""",
        s"""{"$key": [${json(value)}, ${json(value)}], "user": "bob"}""",
        s"""{"$key": {"value": ${json(value)}, "on": true}}""",
        s"{'$key'$blank:$blank${pyRepr(value)}, 'user': 'bob'}",
        s"{'$key': [${pyRepr(value)}, ${pyRepr(value)}], 'n': 1}",
        s"{'$key': (${pyRepr(value)}, ${pyRepr(value)}), 'n': 1}",
        s"Settings(${key.replace('-', '_')}$blank=$blank${pyRepr(value)}, retries=3)",
        s"$key=$value",
        s"$key$blank=$blank${json(value)} user=bob",
        s"https://h.example/p?a=1&$key=${value.replace(" ", "+")}&b=2",
        s"\n$key$blank: $value\nnext: 1",
        s"\nconfig:\n  $key: $value\n  port: 5432",
        s"\n$key: Bearer $value\n"
      )
    } yield shape

  /** Prose and data that carry no credential. */
  private lazy val genNoise: Gen[String] = Gen.oneOf(
    "it's fine",
    "O'Brien said",
    "size 5\" disk",
    "see 'token': [ for details",
    "the \"token\": [ field",
    "a=1&b=2",
    "max_tokens=100",
    """{"model": "gpt-4o"}""",
    "{'a': 'b'}",
    "Is this right?",
    "Reset your password: the link expires."
  )

  /** Ways to carry text: raw, in a JSON string one to three deep, a Python repr, Gson's escapes, a log line. */
  private lazy val wraps: Seq[String => String] = Seq(
    identity,
    d => ujson.Obj("msg" -> d, "n" -> 1).render(),
    d => ujson.Obj("o" -> ujson.Obj("m" -> d).render()).render(),
    d => ujson.Obj("a" -> ujson.Obj("b" -> ujson.Obj("c" -> d).render()).render()).render(),
    d => "{'body': " + pyRepr(d) + "}",
    d =>
      "{\"log\":" + json(d).flatMap {
        case '=' => "\\u003d"
        case '&' => "\\u0026"
        case c   => c.toString
      } + "}",
    d => "level=info msg=" + json(d) + " status=200",
    d => "INFO payload: " + d,
    // not JSON: a truncated body, so B2 reads it whole
    d => ujson.Obj("msg" -> d).render().dropRight(2)
  )

  private lazy val genDoc: Gen[(String, Seq[String])] =
    for {
      count  <- Gen.choose(1, 4)
      fields <- Gen.sequence[List[String], String]((0 until count).map(i => genField(s"Zx${i}xZ")))
      noise  <- Gen.listOfN(count, Gen.option(genNoise))
      sep    <- Gen.oneOf(" ", "\n", " | ")
      wrap   <- Gen.oneOf(wraps)
    } yield {
      val parts = fields.zip(noise).flatMap((f, n) => n.toList :+ f)
      (wrap(parts.mkString(sep)), (0 until count).map(i => s"Zx${i}xZ"))
    }

  "Redaction.redact (clause 1)" should "leave no value under a sensitive key readable, at any escape level up to the cap" in {
    forAll(genDoc) { case (text, markers) =>
      val out = Redaction.redact(text)
      markers.foreach(m => withClue(s"input: $text\noutput: $out\n")((out should not).include(m)))
    }
  }

  "TextRedaction.redact (clause 1)" should "do the same on its own, wherever the text is not JSON" in {
    forAll(genDoc) { case (text, markers) =>
      val out = TextRedaction.redact(text)
      markers.foreach(m => withClue(s"input: $text\noutput: $out\n")((out should not).include(m)))
    }
  }

  it should "end an unquoted value at a newline, the end of its string literal, or & ; , outside quotes" in {
    TextRedaction.redact("password=hunter2\nnext=1") shouldBe s"password=$R\nnext=1"
    TextRedaction.redact("token=abc&n=1") shouldBe s"token=$R&n=1"
    TextRedaction.redact("token=abc;n=1") shouldBe s"token=$R;n=1"
    TextRedaction.redact("token=abc, n=1") shouldBe s"token=$R, n=1"
    TextRedaction.redact("""{"m": "token=abc", "n": 1""") shouldBe s"""{"m": "token=$R", "n": 1"""
    TextRedaction.redact("password='a,b;c' n=1") shouldBe s"password='$R' n=1"
  }

  it should "mask a value at each escape level and map it back to the text as written" in {
    val depth3 = ujson.Obj("a" -> ujson.Obj("b" -> ujson.Obj("c" -> "token=Zq9xQ").render()).render()).render()
    val out    = TextRedaction.redact(depth3.dropRight(1))
    (out should not).include("Zq9xQ")
    TextRedaction.redact("""x {\"password\":\"Zq9xQ\"} y""") shouldBe s"""x {\\"password\\":\\"$R\\"} y"""
    TextRedaction.redact("log password\\u003dZq9xQ\\u0026n=1") shouldBe s"log password\\u003d$R\\u0026n=1"
  }

  it should "mask the rest of the literal beyond the escape-depth cap" in {
    // a value escaped one level deeper than the cap: its key is never read, so the rest of the literal goes
    def escape(s: String): String = ujson.Str(s).render().drop(1).dropRight(1)
    val deep = (0 to TextRedaction.MaxDepth).foldLeft("\"password\": \"Zq9xQ\"")((s, _) => escape(s))
    val out  = TextRedaction.redact("start \"" + deep + "\" end")
    (out should not).include("Zq9xQ")
    out should startWith("start \"")
    // with no closing literal at the cap, the rest of the text
    (TextRedaction.redact("start " + deep) should not).include("Zq9xQ")
  }

  "TextRedaction.redact (clause 2)" should "mask every match of a detector, whatever surrounds it" in {
    val tokens = Seq(
      "sk-abcdefghijklmnopqrstuvwx",
      "sk-proj-abcdefghijklmnopqrstuvwx_-",
      "sk-ant-api03-abcdefghijklmnopqrstuvwx",
      "AIzaSyA1234567890abcdefghijklmnopqrstuv",
      "pa-abcdefghijklmnopqrstuvwx",
      "pk-lf-abcdefghij1234",
      "sk-lf-abcdefghij1234",
      "AKIAABCDEFGHIJKLMNOP",
      "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.c2lnbmF0dXJl"
    )
    for {
      token <- tokens
      text  <- Seq(s"key $token here", s"($token)", s"x=$token", s"\"$token\"", s"'$token'", s"[$token]")
    } withClue(text)((TextRedaction.redact(text) should not).include(token))
    val pem = "-----BEGIN PRIVATE KEY-----\nMIIEvQIBADANBgkqhkiG9w0BAQEFAASC\n-----END PRIVATE KEY-----"
    (TextRedaction.redact(s"got $pem ok") should not).include("MIIEvQIBADANBgkqhkiG9w0BAQEFAASC")
    (TextRedaction.redact("sent Bearer abcdefghijklmnop to x") should not).include("abcdefghijklmnop")
    (TextRedaction.redact("postgres://bob:Zq9xQpass@db:5432/x") should not).include("Zq9xQpass")
  }

  it should "mask a URL's userinfo password of any length, after a user name of any length (#3429 review)" in {
    Seq(257, 300, 10000).foreach { len =>
      val password = "x" * len
      val out      = TextRedaction.redact(s"https://alice:$password@db.example.com/")
      withClue(len)(out shouldBe "https://alice:[REDACTED]@db.example.com/")
      (TextRedaction.redact(s"https://${"u" * len}:pw$password@db.example.com/") should not).include("pw")
      (TextRedaction.redactCut(s"connect https://alice:$password") should not).include("xxxx")
    }
  }

  /** Characters RFC 3986 allows in userinfo, besides `%XX`: unreserved and sub-delims (a password may hold `:` too). */
  private lazy val userinfoChars: Seq[String] =
    (('a' to 'z') ++ ('A' to 'Z') ++ ('0' to '9') ++ "-._~!$&'()*+,;=").map(_.toString) :+ "%40"

  private lazy val genUserinfo: Gen[(String, String, String)] =
    for {
      prefix <- Gen.oneOf("", ":", ": ", "x: ", "see ", "a,b ", "{\"u\": \"", "::")
      scheme <- Gen.oneOf("https", "postgres", "custom+", "x-y.", "a1-", "svn+ssh", "z")
      user   <- Gen.choose(0, 12).flatMap(n => Gen.listOfN(n, Gen.oneOf(userinfoChars)).map(_.mkString))
      before <- Gen.choose(0, 6).flatMap(n => Gen.listOfN(n, Gen.oneOf(userinfoChars :+ ":")).map(_.mkString))
      after  <- Gen.choose(0, 6).flatMap(n => Gen.listOfN(n, Gen.oneOf(userinfoChars :+ ":")).map(_.mkString))
    } yield (prefix + scheme, user, before + "Zq9Pw7x" + after)

  it should "never leave a URL's userinfo password readable, whatever the user name and the text before it (#3429 review)" in {
    forAll(genUserinfo) { case (prefix, user, password) =>
      val url = s"$prefix://$user:$password@db.example.com/x"
      withClue(url)((TextRedaction.redact(url) should not).include("Zq9Pw7x"))
      // cut mode: the `@` may lie past the cut of a long body's prefix
      val cut = s"$prefix://$user:$password"
      withClue(s"cut: $cut")((TextRedaction.redactCut(cut) should not).include("Zq9Pw7x"))
    }
    (TextRedaction.redact(": https://alice:opaqueValue77@db.example.com/") should not).include("opaqueValue77")
    (TextRedaction.redact("https://alice,bob:opaqueValue77@db.example.com/") should not).include("opaqueValue77")
    (TextRedaction.redact("custom+://alice:opaqueValue77@db.example.com/") should not).include("opaqueValue77")
  }

  it should "read a sensitive key of any length (#3429 review)" in {
    val key = "a_" * 100 + "password"
    TextRedaction.redact(s"$key=Zq9xQ") shouldBe s"$key=[REDACTED]"
  }

  "TextRedaction.redact" should "leave text with no sensitive key and no detector match unchanged" in {
    forAll(Gen.listOf(genNoise).map(_.mkString(" "))) { text =>
      val plain = text.replace("token", "tok").replace("password", "pass")
      TextRedaction.redact(plain) shouldBe plain
    }
  }

  private lazy val genFuzz: Gen[String] =
    Gen
      .listOf(
        Gen.oneOf(
          Gen.oneOf(
            "\\",
            "\\\\",
            "\\u",
            "\\u0027",
            "\\u0022",
            "\\uZZZZ",
            "\\n",
            "\"",
            "'",
            "&",
            "=",
            ":",
            ",",
            "[",
            "]",
            "{",
            "}",
            "(",
            ")",
            " ",
            "\n",
            "password",
            "token=",
            "'secret': ",
            "Bearer ",
            "Cookie: ",
            "https://u:p@h",
            "[REDACTED]"
          ),
          Gen.alphaNumStr.map(_.take(4))
        )
      )
      .map(_.mkString)

  it should "never throw, whatever the input" in {
    forAll(genFuzz) { text =>
      Try(Redaction.redact(text)).isSuccess shouldBe true
      Try(TextRedaction.redact(text)).isSuccess shouldBe true
      Try(Redaction.safeBody(text, 16)).isSuccess shouldBe true
    }
  }

  it should "return null and the empty string as they are" in {
    TextRedaction.redact(null) shouldBe null
    TextRedaction.redact("") shouldBe ""
  }
}
