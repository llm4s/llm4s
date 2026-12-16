package org.llm4s.util

import org.llm4s.util.Margin.margin
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class MarginSpec extends AnyFlatSpec with Matchers {

  private val table = "| Plan | Seats |\n|------|-------|\n| Pro  | 5     |"

  "margin" should "strip the template's margin as stripMargin does" in {
    val n = 3
    margin"""Generate $n pairs:
            |
            |  indented
            |Done.""" shouldBe s"""Generate $n pairs:
                                  |
                                  |  indented
                                  |Done.""".stripMargin
  }

  it should "keep a value's lines whole, a Markdown table's leading | too" in {
    // stripMargin after interpolation cuts the | that starts each of the value's lines but its first
    s"""Document:
       |$table
       |End.""".stripMargin shouldBe "Document:\n| Plan | Seats |\n------|-------|\n Pro  | 5     |\nEnd."
    margin"""Document:
            |$table
            |End.""" shouldBe s"Document:\n$table\nEnd."
  }

  it should "keep the text after a value on its line, and the escapes and $$ of s" in {
    val v = "x"
    margin"""a: $v |b
            |c\td $$5""" shouldBe "a: x |b\nc\td $5"
  }

  it should "write a value as s does, null too" in {
    val none: String = null
    margin"""a $none ${1 + 1}""" shouldBe s"a $none ${1 + 1}"
  }
}
