package org.llm4s.agent.memory

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class KeywordTokensSpec extends AnyFlatSpec with Matchers {

  private def scoreOf(query: String, content: String): Double =
    KeywordTokens.score(KeywordTokens.searchPhrases(query), content)

  "queryPhrases" should "remove quotes and asterisks" in {
    KeywordTokens.queryPhrases("\"scala\" java*") shouldBe Seq("scala", "java")
    KeywordTokens.queryPhrases("\"functional programming\"") shouldBe Seq("functional", "programming")
  }

  it should "treat colons and parentheses as spaces, keeping case and every other character" in {
    KeywordTokens.queryPhrases("title:(scala OR java)") shouldBe Seq("title", "scala", "OR", "java")
    KeywordTokens.queryPhrases("title:scala") shouldBe Seq("title", "scala")
    KeywordTokens.queryPhrases("scala(java)kotlin") shouldBe Seq("scala", "java", "kotlin")
    KeywordTokens.queryPhrases("berlin-based team?") shouldBe Seq("berlin-based", "team?")
  }

  it should "split on any run of whitespace and give no empty phrase" in {
    KeywordTokens.queryPhrases("  scala \t\n java   ") shouldBe Seq("scala", "java")
    KeywordTokens.queryPhrases("") shouldBe Seq.empty
    KeywordTokens.queryPhrases("   ") shouldBe Seq.empty
    KeywordTokens.queryPhrases("\" * : ( )") shouldBe Seq.empty
  }

  "searchPhrases" should "give each phrase as its words" in {
    KeywordTokens.searchPhrases("berlin-based") shouldBe Seq(Vector("berlin", "based"))
    KeywordTokens.searchPhrases("Scala java-ee") shouldBe Seq(Vector("scala"), Vector("java", "ee"))
  }

  it should "remove phrases that are the same once folded" in {
    KeywordTokens.searchPhrases("Scala scala SCALA") shouldBe Seq(Vector("scala"))
    KeywordTokens.searchPhrases("java Scala JAVA") shouldBe Seq(Vector("java"), Vector("scala"))
  }

  it should "drop phrases that have no word" in {
    KeywordTokens.searchPhrases("?? -- !!") shouldBe Seq.empty
    KeywordTokens.searchPhrases("?? scala !!") shouldBe Seq(Vector("scala"))
  }

  it should "fold case and a Latin letter's accent" in {
    KeywordTokens.searchPhrases("École") shouldBe Seq(Vector("ecole"))
  }

  "score" should "be 1.0 when a phrase's words occur adjacent and in order" in {
    scoreOf("berlin-based", "A Berlin-based team") shouldBe 1.0
    scoreOf("berlin-based", "berlin based") shouldBe 1.0
  }

  it should "be 0.0 when the words occur in another order or apart" in {
    scoreOf("berlin-based", "based in Berlin") shouldBe 0.0
    scoreOf("berlin-based", "Berlin is where it is based") shouldBe 0.0
  }

  it should "be the share of the phrases that occur" in {
    scoreOf("scala haskell", "I write Scala") shouldBe 0.5
    scoreOf("scala haskell ocaml", "Scala and OCaml") shouldBe (2.0 / 3.0)
    scoreOf("scala haskell", "Scala and Haskell") shouldBe 1.0
    scoreOf("scala haskell", "Rust only") shouldBe 0.0
  }

  it should "match whole words only, never part of a longer word" in {
    scoreOf("I", "Berlin") shouldBe 0.0
    scoreOf("I", "I live in Berlin") shouldBe 1.0
    scoreOf("scala", "scalable") shouldBe 0.0
  }
}
