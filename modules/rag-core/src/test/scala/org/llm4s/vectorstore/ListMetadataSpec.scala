package org.llm4s.vectorstore

import org.llm4s.vectorstore.MetadataFilter._
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/**
 * What `ContainsAny` and `ContainsAll` read as a list (`ListMetadata`), checked over the SQLite store (#4284).
 * `MetadataFilterMatrix.listCases` run the same filters against every store; this spec holds the values too large, or
 * too odd, for some of them to store.
 */
class ListMetadataSpec extends AnyWordSpec with Matchers {

  private def idsOf(filter: MetadataFilter, values: (String, String)*): Set[String] = {
    val store = SQLiteVectorStore.inMemory().fold(e => fail(e.formatted), identity)
    try {
      val records = values.map { case (id, v) => VectorRecord(id, Array(1f, 0f), None, Map("tags" -> v)) }
      store.upsertBatch(records).fold(e => fail(e.formatted), identity)
      store.list(limit = 100, filter = Some(filter)).fold(e => fail(e.formatted), _.map(_.id).toSet)
    } finally store.close()
  }

  private val anyList = ContainsAll("tags", Set.empty)

  "A list filter" should {
    "find an element of a long list" in {
      val long = (1 to 20000).map(i => s"\"tag$i\"").mkString("[", ",", "]")
      idsOf(ContainsAny("tags", Set("tag20000")), "long" -> long) shouldBe Set("long")
      idsOf(ContainsAll("tags", Set("tag1", "tag20000")), "long" -> long) shouldBe Set("long")
      idsOf(ContainsAll("tags", Set("tag1", "tag20001")), "long" -> long) shouldBe empty
    }

    "read a value with at most 500 opening brackets, of either kind, and no deeper one" in {
      def nested(levels: Int) = "[" * levels + "]" * levels
      val objects             = "[" + "{\"a\":" * 500 + "1" + "}" * 500 + "]"
      idsOf(
        anyList,
        "500"     -> nested(500),
        "501"     -> nested(501),
        "20000"   -> nested(20000),
        "open"    -> "[" * 20000,
        "objects" -> objects
      ) shouldBe Set("500")
    }

    "not read text after a NUL character as part of a list, or ignore it" in {
      idsOf(anyList, "nul" -> "[\"scala\"]\u0000 x", "alone" -> "\u0000", "plain" -> "[\"scala\"]") shouldBe Set(
        "plain"
      )
    }

    "tell a list's element from a substring of it, which Contains does not" in {
      val values = Seq("java" -> "[\"java\"]", "javascript" -> "[\"javascript\"]")
      idsOf(ContainsAny("tags", Set("java")), values*) shouldBe Set("java")
      idsOf(Contains("tags", "java"), values*) shouldBe Set("java", "javascript")
    }
  }
}
