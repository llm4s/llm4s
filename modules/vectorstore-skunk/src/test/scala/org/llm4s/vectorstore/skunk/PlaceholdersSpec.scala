package org.llm4s.vectorstore.skunk

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class PlaceholdersSpec extends AnyFlatSpec with Matchers {

  "Placeholders.number" should "number the parameters from the first given" in {
    Placeholders.number("a = ? AND b IN (?,?)", 2) shouldBe "a = $2 AND b IN ($3,$4)"
  }

  it should "leave a question mark inside a quoted literal" in {
    Placeholders.number("metadata->>? ~ '^-?[0-9]+' AND id LIKE ? ESCAPE E'\\\\'", 1) shouldBe
      "metadata->>$1 ~ '^-?[0-9]+' AND id LIKE $2 ESCAPE E'\\\\'"
  }
}
