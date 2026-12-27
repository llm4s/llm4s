package org.llm4s.rag.permissions.pg

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class PgSearchIndexCorruptRecordWarningSpec extends AnyFlatSpec with Matchers {

  private val id = PgSearchIndex.chunkId(3, "https://example.com/report?token=s3cr3t-value", 0)

  "The corrupt vector warning" should "not hold the record id or anything from the document id" in {
    val warning = PgSearchIndex.corruptRecordWarning(id, 768)

    (warning should not).include("s3cr3t-value")
    (warning should not).include("example.com")
    (warning should not).include(id)
    warning should include("embedding_dim=768")
  }

  it should "name the row by the first 12 hex digits of the id's SHA-256" in {
    // printf 'abc' | sha256sum
    PgSearchIndex.corruptRecordWarning("abc", 3) should include("id_sha256=ba7816bf8f01,")
  }
}
