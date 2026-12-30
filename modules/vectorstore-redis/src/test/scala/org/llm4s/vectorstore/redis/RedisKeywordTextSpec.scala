package org.llm4s.vectorstore.redis

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class RedisKeywordTextSpec extends AnyFlatSpec with Matchers {

  import RedisKeywordText.*

  "words" should "split at punctuation and whitespace, Unicode punctuation too" in {
    words("He said \"hi\" and left") shouldBe Seq("He", "said", "hi", "and", "left")
    words("“quoted” ¿qué? «guillemets»") shouldBe Seq("quoted", "qué", "guillemets")
    words("state-of-the-art, title: C++") shouldBe Seq("state", "of", "the", "art", "title", "C")
    words("it's 5\" pipe") shouldBe Seq("it", "s", "5", "pipe")
  }

  it should "keep digits, underscores and combining marks inside a word" in {
    words("E4421 snake_case") shouldBe Seq("E4421", "snake_case")
    // e followed by a combining acute accent stays one word
    words("cafe\u0301 au lait") shouldBe Seq("cafe\u0301", "au", "lait")
  }

  it should "find space-separated non-Latin words" in {
    words("привет мир") shouldBe Seq("привет", "мир")
    words("καλημέρα κόσμε") shouldBe Seq("καλημέρα", "κόσμε")
  }

  it should "leave unsegmented scripts out, and find nothing in a blank or punctuation-only text" in {
    words("日本語のテキスト and Scala") shouldBe Seq("and", "Scala")
    words("") shouldBe empty
    words("  \"  ") shouldBe empty
  }

  "unsegmented" should "find the Han, Hiragana, Katakana and Hangul runs, with the prolonged sound mark" in {
    unsegmented("日本語のテキストを検索する") shouldBe Seq("日本語のテキストを検索する")
    unsegmented("Scala 日本語、検索 and 한국어") shouldBe Seq("日本語", "検索", "한국어")
    unsegmented("コーヒー") shouldBe Seq("コーヒー")
    unsegmented("plain words") shouldBe empty
  }

  "bigrams" should "be a run's overlapping pairs, a lone character its own" in {
    bigrams("日本語") shouldBe Seq("日本", "本語")
    bigrams("日") shouldBe Seq("日")
    bigrams("") shouldBe empty
    // a character outside the Basic Multilingual Plane is one character, not two halves
    bigrams("𠮷野家") shouldBe Seq("𠮷野", "野家")
  }

  "termsField and gramsField" should "be what a document is indexed by" in {
    termsField("A “state-of-the-art” compiler") shouldBe "A state of the art compiler"
    gramsField("日本語 and 検索") shouldBe "日本 本語 , 検索"
    gramsField("no such runs") shouldBe ""
  }

  "query" should "match any word, and each unsegmented run as the phrase of its bigrams" in {
    query("scala OR java scala", "terms", "grams") shouldBe Some("@terms:(scala | or | java)")
    query("日本語", "terms", "grams") shouldBe Some("@grams:\"日本 本語\"")
    query("Scala 日本語", "terms", "grams") shouldBe Some("(@terms:(scala)) | (@grams:\"日本 本語\")")
  }

  it should "carry no query syntax: quotes, operators and field names become words" in {
    query("\"it's\" fine", "terms", "grams") shouldBe Some("@terms:(it | s | fine)")
    query("title:scala +x -y (z) ^w *", "terms", "grams") shouldBe Some("@terms:(title | scala | x | y | z | w)")
  }

  it should "lower-case its ASCII letters, as the server does not for a word that reads as a number" in {
    query("Error 5E3 INF", "terms", "grams") shouldBe Some("@terms:(error | 5e3 | inf)")
    // every other letter is left for the server to fold: Java's forms are not always the server's
    query("ΣΟΦΟΣ", "terms", "grams") shouldBe Some("@terms:(ΣΟΦΟΣ)")
    query("İstanbul ÉTÉ", "terms", "grams") shouldBe Some("@terms:(İstanbul | ÉtÉ)")
    lowerCase("İstanbul") shouldBe "İstanbul"
    lowerCase("𐐀") shouldBe "𐐀"
  }

  it should "leave out a word with no letter or digit, which the server reads as syntax" in {
    query("case _ =>", "terms", "grams") shouldBe Some("@terms:(case)")
    query("_ __", "terms", "grams") shouldBe None
    words("a _ b __c") shouldBe Seq("a", "b", "__c")
  }

  it should "be None for a query with no word: blank, or punctuation only" in {
    query("", "terms", "grams") shouldBe None
    query("   ", "terms", "grams") shouldBe None
    query("\" * ( )", "terms", "grams") shouldBe None
  }
}
