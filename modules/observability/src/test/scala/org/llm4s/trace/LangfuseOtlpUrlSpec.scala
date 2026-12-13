package org.llm4s.trace

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

/** `LANGFUSE_URL` may name the host, or end with one of Langfuse's API paths; every export and score goes through it. */
class LangfuseOtlpUrlSpec extends AnyFunSuite with Matchers {

  private val host = "https://cloud.langfuse.com"

  private val apiPaths =
    Seq("/api/public/ingestion", "/api/public/otel/v1/traces", "/api/public/otel", "/api/public/scores")

  private val tracesPath = "/api/public/otel/v1/traces"
  private val scoresPath = "/api/public/scores"

  /** Each input, and the host `baseUrl` should read from it. */
  private val cases: Seq[(String, String)] =
    Seq(
      host                                                 -> host,
      s"$host/"                                            -> host,
      s"  $host  "                                         -> host,
      s" $host/ "                                          -> host,
      "https://example.com/langfuse/api/public/ingestion"  -> "https://example.com/langfuse",
      "https://example.com/langfuse/api/public/ingestion/" -> "https://example.com/langfuse",
      "https://example.com/langfuse"                       -> "https://example.com/langfuse",
      "http://localhost:3000"                              -> "http://localhost:3000"
    ) ++ apiPaths.flatMap(path => Seq(s"$host$path" -> host, s"$host$path/" -> host))

  test("baseUrl reads the host out of every shape LANGFUSE_URL may take") {
    cases.foreach { case (input, expected) =>
      withClue(s"input '$input': ")(LangfuseOtlp.baseUrl(input) shouldBe expected)
    }
  }

  test("baseUrl leaves a path segment in the middle of the URL alone") {
    LangfuseOtlp.baseUrl("https://example.com/api/public/ingestion/x") shouldBe
      "https://example.com/api/public/ingestion/x"
    LangfuseOtlp.baseUrl("https://example.com/api/public/otel/v1/traces/x") shouldBe
      "https://example.com/api/public/otel/v1/traces/x"
  }

  test("baseUrl strips only the last API path") {
    LangfuseOtlp.baseUrl(s"$host/api/public/scores/api/public/ingestion") shouldBe s"$host/api/public/scores"
  }

  test("baseUrl removes the whole OTel traces path, not just its /api/public/otel prefix") {
    LangfuseOtlp.baseUrl(s"$host$tracesPath") shouldBe host
  }

  test("baseUrl with a doubled trailing slash drops one slash and no more (current behaviour)") {
    // Pinned, not endorsed: only one trailing slash is trimmed before the suffixes are looked for.
    LangfuseOtlp.baseUrl(s"$host//") shouldBe host
    LangfuseOtlp.baseUrl(s"$host/api/public/ingestion//") shouldBe s"$host/api/public/ingestion"
  }

  test("tracesUrl and scoresUrl add their own path to the base, whatever the input, with no doubled path") {
    cases.foreach { case (input, expected) =>
      withClue(s"input '$input': ") {
        LangfuseOtlp.tracesUrl(input) shouldBe expected + tracesPath
        LangfuseOtlp.scoresUrl(input) shouldBe expected + scoresPath
      }
    }
  }
}
