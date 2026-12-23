package org.llm4s.agent.harness

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class FileToolLimitsSpec extends AnyFlatSpec with Matchers {
  private val defaults = FileToolLimits.default
  private val distinct = FileToolLimits(3, 5, 7, 300)

  "FileToolLimits" should "have the documented defaults" in {
    defaults shouldBe FileToolLimits(2000, 2000, 500, 40000)
    FileToolLimits.MinResultChars shouldBe 256
  }

  it should "change only readLimit with withReadLimit" in {
    defaults.withReadLimit(11) shouldBe FileToolLimits(readLimit = 11)
    distinct.withReadLimit(11) shouldBe FileToolLimits(11, 5, 7, 300)
  }

  it should "change only maxLineChars with withMaxLineChars" in {
    defaults.withMaxLineChars(13) shouldBe FileToolLimits(maxLineChars = 13)
    distinct.withMaxLineChars(13) shouldBe FileToolLimits(3, 13, 7, 300)
  }

  it should "change only maxResults with withMaxResults" in {
    defaults.withMaxResults(17) shouldBe FileToolLimits(maxResults = 17)
    distinct.withMaxResults(17) shouldBe FileToolLimits(3, 5, 17, 300)
  }

  it should "change only maxResultChars with withMaxResultChars" in {
    defaults.withMaxResultChars(401) shouldBe FileToolLimits(maxResultChars = 401)
    distinct.withMaxResultChars(401) shouldBe FileToolLimits(3, 5, 7, 401)
  }

  it should "chain setters to the same value as apply" in {
    defaults.withReadLimit(11).withMaxLineChars(13).withMaxResults(17).withMaxResultChars(401) shouldBe
      FileToolLimits(11, 13, 17, 401)
  }

  it should "reject readLimit 0 and accept 1" in {
    an[IllegalArgumentException] should be thrownBy FileToolLimits(readLimit = 0)
    FileToolLimits(readLimit = 1).readLimit shouldBe 1
  }

  it should "reject maxLineChars 0 and accept 1" in {
    an[IllegalArgumentException] should be thrownBy FileToolLimits(maxLineChars = 0)
    FileToolLimits(maxLineChars = 1).maxLineChars shouldBe 1
  }

  it should "reject maxResults 0 and accept 1" in {
    an[IllegalArgumentException] should be thrownBy FileToolLimits(maxResults = 0)
    FileToolLimits(maxResults = 1).maxResults shouldBe 1
  }

  it should "reject maxResultChars 255 and accept 256" in {
    an[IllegalArgumentException] should be thrownBy FileToolLimits(maxResultChars = 255)
    FileToolLimits(maxResultChars = 256).maxResultChars shouldBe 256
  }

  it should "identify the invalid field when a setter rejects a value" in {
    intercept[IllegalArgumentException](defaults.withReadLimit(0)).getMessage should include("readLimit")
    intercept[IllegalArgumentException](defaults.withMaxLineChars(0)).getMessage should include("maxLineChars")
    intercept[IllegalArgumentException](defaults.withMaxResults(0)).getMessage should include("maxResults")
    intercept[IllegalArgumentException](defaults.withMaxResultChars(255)).getMessage should include("maxResultChars")
  }
}
