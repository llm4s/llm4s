package org.llm4s.util

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * The shape issues that were open against the heuristic `Redaction` (#1932, #1965), each with its issue's
 * reproducers, re-run against the B2 contract (salvaged from #1959's `RedactionOpenIssuesSpec`). Each one that is a
 * clause-1 leak is fixed; what B2 does not promise (valid JSON, idempotence, exact value boundaries) is not checked.
 */
class RedactionOpenIssuesSpec extends AnyFlatSpec with Matchers {

  /** `~27` and the like stand for a JSON escape (a backslash, `u00` and the hex digits). */
  private def u(s: String): String = s.replace("~", "\\" + "u00")

  private def hides(input: String, secrets: String*): Unit = {
    val out = Redaction.redact(input)
    secrets.foreach(s => withClue(s"input: $input\noutput: $out\n")((out should not).include(s)))
  }

  "Redaction.redact" should "not let a container a JSON string mentions expose a later key=value (#1689)" in {
    hides("""{"msg": "the \"token\": [ field; login password=hunter2secret ok"}""", "hunter2", "secret ok")
    hides("""{"a": "\"token\": [ password=ab12CDEF"}""", "ab12", "CDEF")
    hides("""{"a": "\"token\": [ password=s3cr3tXYZ"}""", "s3cr3t", "XYZ", "cr")
  }

  it should "not let an escaped-quote query value swallow the key of the field after it (#1752)" in {
    hides(u("""?token=~27:"password":Basic client_secretZ107x3K9mQ"""), "Z107x3K9mQ")
    hides(u("""?token=~27:"password":Basic abc_Z107x3K9mQ"""), "Z107x3K9mQ")
  }

  it should "redact a key after a JSON-escaped line break, and key=\\\"value\\\" in plain text (#1765)" in {
    hides("""{"config":"[server]\nTOKEN=s3cr3tvalue\nport=8080"}""", "s3cr3tvalue")
    hides(
      ujson.Obj("o" -> ujson.Obj("config" -> "[server]\nTOKEN=s3cr3tvalue\nport=8080").render()).render(),
      "s3cr3tvalue"
    )
    hides(ujson.Obj("config" -> "db:\n  password: s3cr3tvalue\n  port: 5432").render(), "s3cr3tvalue")
    hides(ujson.Obj("env" -> "API_KEY=s3cr3tvalue\r\nDEBUG=1").render(), "s3cr3tvalue")
    hides("""login token=\"s3cr3t value\" ok""", "s3cr3t")
  }

  it should "not let a masked value's stray quote change how a later Python repr pairs its quotes (#1777)" in {
    hides("x \"{'token': 't=\"d'}\"\nmsg=\"cfg={'auth_token': \"SEK\", 'a': 'b'}\"", "SEK")
  }

  it should "not let an unclosed escaped-quote value pair with the next pair's opening quote (#1782)" in {
    hides("""password=\"abc def Cookie: sid=1 token=\"SEK1\" ok""", "SEK1", "abc def")
    hides("""password=\"abc def Kookie: sid=1 token=\"SEK1\" ok""", "SEK1", "abc def")
  }

  it should "redact a tuple under a sensitive key, and leaves after a mention with an odd number of quotes (#1788)" in {
    hides("""{'token': ('SEK', "SEK'")}""", "SEK")
    hides(ujson.Obj("msg" -> """{'note': 'see "password": " here', 'apiKey': ["SEKone", "SEKtwo"]}""").render(), "SEK")
    hides(
      ujson
        .Obj("o" -> ujson.Obj("msg" -> """{'note': 'see "password": " here', 'apiKey': ["SEKone"]}""").render())
        .render(),
      "SEKone"
    )
  }

  it should "redact a Bearer before a quoted pair, a query before doubly escaped JSON, and a value after \\n (#1799)" in {
    hides("""{"h": "Bearer password=\"S3K\""}""", "S3K")
    hides("""?token=abc,{\\\"api_key\\\":\\\"S3K\\\"}""", "S3K", "abc")
    hides("""{"log": "x\ntoken='S3K'"}""", "S3K")
  }

  it should "redact a sensitive key in indented YAML, in every scalar style and nested (#1844)" in {
    hides(
      "spec:\n  client_assertion: eyJhbGciOiJSUzI1NiJ9xyzABC\n  saml_assertion: 'PHNhbWw6QXNzZXJ0aW9u'\n" +
        "  samlAssertion: \"PHNhbWw6QXNzZXJ0aW9u2\"\n  name: app",
      "eyJhbGciOiJSUzI1NiJ9xyzABC",
      "PHNhbWw6QXNzZXJ0aW9u"
    )
    hides(
      "database:\n  host: db\n  password: hunter2\n  nested:\n    apiKey: sk-test-123\n  - token: abc123",
      "hunter2",
      "sk-test-123",
      "abc123"
    )
    hides(ujson.Obj("config" -> "auth:\n  client_secret: 's3cr3t'\n  port: 1").render(), "s3cr3t")
  }

  it should "keep an empty pair value inside a nested string from swallowing what follows (#1800)" in {
    // nothing to hide: the inner JSON stays JSON, since B1 reads it and B2 masks only the empty value's segment
    Seq(
      """{"o":"{\"a\":\"password=\",\"b\":1}"}""",
      """{"o":"{\"a\":\"Basic token=\",\"b\":1}"}"""
    ).foreach { input =>
      val out = Redaction.redact(input)
      noException should be thrownBy ujson.read(ujson.read(out)("o").str)
    }
  }
}
