package org.llm4s.util

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class ExactMatcherSpec extends AnyFlatSpec with Matchers {

  private def masked(patterns: Seq[String], input: String, placeholder: String = "*"): String =
    ExactMatcher(patterns).replaceAll(input, placeholder)

  "ExactMatcher.replaceAll" should "mask one pattern once, several times, at the start and at the end" in {
    masked(Seq("secret"), "a secret here") shouldBe "a * here"
    masked(Seq("secret"), "secret, secret and secret") shouldBe "*, * and *"
    masked(Seq("secret"), "secret first") shouldBe "* first"
    masked(Seq("secret"), "last secret") shouldBe "last *"
    masked(Seq("secret"), "secret") shouldBe "*"
  }

  it should "leave the input alone with no patterns, and return an empty input empty" in {
    masked(Seq.empty, "nothing to hide") shouldBe "nothing to hide"
    masked(Seq("secret"), "") shouldBe ""
    masked(Seq.empty, "") shouldBe ""
  }

  it should "match nothing for an empty-string pattern" in {
    masked(Seq(""), "abc") shouldBe "abc"
    masked(Seq("", "b"), "abc") shouldBe "a*c"
  }

  it should "mask the longest of nested patterns" in {
    masked(Seq("ab", "abc"), "abc") shouldBe "*"
    masked(Seq("abc", "ab"), "abcd") shouldBe "*d"
    masked(Seq("abc", "b"), "xabcx") shouldBe "x*x"
    masked(Seq("b", "abc"), "xabx") shouldBe "xa*x"
  }

  it should "mask a run of overlapping occurrences once" in {
    masked(Seq("aa"), "aaaa") shouldBe "*"
    masked(Seq("aa"), "aaa") shouldBe "*"
    masked(Seq("abc", "bcd"), "abcd") shouldBe "*"
    masked(Seq("abc", "cde", "efg"), "xabcdefgx") shouldBe "x*x"
  }

  it should "mask adjacent occurrences that do not overlap separately" in {
    masked(Seq("ab", "cd"), "abcd") shouldBe "**"
    masked(Seq("ab"), "abab") shouldBe "**"
  }

  it should "leave an incomplete occurrence alone" in {
    masked(Seq("secret"), "a secre") shouldBe "a secre"
    masked(Seq("secret"), "ecret secre") shouldBe "ecret secre"
    masked(Seq("secret"), "secresecret") shouldBe "secre*"
  }

  it should "match characters outside ASCII, a surrogate pair included" in {
    val emoji = "😀"
    masked(Seq("café"), "un café noir") shouldBe "un * noir"
    masked(Seq("秘密"), "这是秘密吗") shouldBe "这是*吗"
    masked(Seq(s"key${emoji}x"), s"a key${emoji}x b") shouldBe "a * b"
    masked(Seq(emoji), s"${emoji}a$emoji") shouldBe "*a*"
  }

  it should "use a placeholder of any length" in {
    masked(Seq("secret"), "a secret b", "[REDACTED]") shouldBe "a [REDACTED] b"
    masked(Seq("a-very-long-secret"), "x a-very-long-secret y", "#") shouldBe "x # y"
    masked(Seq("secret"), "a secret b", "") shouldBe "a  b"
  }

  "ExactMatcher.jsonEscaped" should "give a value as JSON writes it, without the quotes" in {
    ExactMatcher.jsonEscaped("plain") shouldBe "plain"
    ExactMatcher.jsonEscaped("say \"hi\"") shouldBe "say \\\"hi\\\""
    ExactMatcher.jsonEscaped("back\\slash") shouldBe "back\\\\slash"
    ExactMatcher.jsonEscaped("two\nlines") shouldBe "two\\nlines"
    ExactMatcher.jsonEscaped("ctrl\u0001x") shouldBe "ctrl\\u0001x"
    ExactMatcher.jsonEscaped("a\tb") shouldBe "a\\tb"
  }

  it should "let a matcher find a secret inside JSON text" in {
    val secret = "pa\"ss\\wd"
    val json   = ujson.write(ujson.Obj("password" -> secret))
    masked(Seq(secret, ExactMatcher.jsonEscaped(secret)), json) shouldBe """{"password":"*"}"""
  }
}
