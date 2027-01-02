package org.llm4s.vectorstore.chroma

import org.llm4s.error.ValidationError
import org.llm4s.vectorstore.MetadataFilter
import org.llm4s.vectorstore.MetadataFilter.*
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant

class ChromaQueriesSpec extends AnyFlatSpec with Matchers with EitherValues {

  import ChromaQueries.Query

  "ChromaQueries.translate" should "map supported filters to Chroma where JSON" in {
    ChromaQueries.translate(All).value shouldBe Query.Everything
    ChromaQueries.translate(Equals("lang", "en")).value shouldBe Query.Where(
      ujson.Obj("lang" -> ujson.Obj("$eq" -> "en"))
    )
    ChromaQueries.translate(In("lang", Set.empty)).value shouldBe Query.Nothing
    ChromaQueries.translate(In("lang", Set("fr", "en"))).value shouldBe Query.Where(
      ujson.Obj("lang" -> ujson.Obj("$in" -> ujson.Arr("en", "fr")))
    )
    ChromaQueries.translate(And(Equals("a", "1"), Equals("b", "2"))).value shouldBe Query.Where(
      ujson.Obj(
        "$and" -> ujson.Arr(
          ujson.Obj("a" -> ujson.Obj("$eq" -> "1")),
          ujson.Obj("b" -> ujson.Obj("$eq" -> "2"))
        )
      )
    )
    ChromaQueries.translate(Or(Equals("a", "1"), Equals("b", "2"))).value shouldBe Query.Where(
      ujson.Obj(
        "$or" -> ujson.Arr(
          ujson.Obj("a" -> ujson.Obj("$eq" -> "1")),
          ujson.Obj("b" -> ujson.Obj("$eq" -> "2"))
        )
      )
    )
  }

  it should "push negation down with De Morgan's laws and Chroma $ne / $nin" in {
    ChromaQueries.translate(Not(All)).value shouldBe Query.Nothing
    ChromaQueries.translate(Not(Not(Equals("lang", "en")))).value shouldBe Query.Where(
      ujson.Obj("lang" -> ujson.Obj("$eq" -> "en"))
    )
    ChromaQueries.translate(Not(Equals("lang", "en"))).value shouldBe Query.Where(
      ujson.Obj("lang" -> ujson.Obj("$ne" -> "en"))
    )
    ChromaQueries.translate(Not(In("lang", Set.empty))).value shouldBe Query.Everything
    ChromaQueries.translate(Not(In("lang", Set("fr", "en")))).value shouldBe Query.Where(
      ujson.Obj("lang" -> ujson.Obj("$nin" -> ujson.Arr("en", "fr")))
    )
    ChromaQueries.translate(Not(And(Equals("a", "1"), Equals("b", "2")))).value shouldBe Query.Where(
      ujson.Obj(
        "$or" -> ujson.Arr(
          ujson.Obj("a" -> ujson.Obj("$ne" -> "1")),
          ujson.Obj("b" -> ujson.Obj("$ne" -> "2"))
        )
      )
    )
    ChromaQueries.translate(Not(Or(Equals("a", "1"), Equals("b", "2")))).value shouldBe Query.Where(
      ujson.Obj(
        "$and" -> ujson.Arr(
          ujson.Obj("a" -> ujson.Obj("$ne" -> "1")),
          ujson.Obj("b" -> ujson.Obj("$ne" -> "2"))
        )
      )
    )
  }

  it should "simplify And/Or with Everything and Nothing" in {
    ChromaQueries.translate(And(All, Equals("a", "1"))).value shouldBe Query.Where(
      ujson.Obj("a" -> ujson.Obj("$eq" -> "1"))
    )
    ChromaQueries.translate(And(Equals("a", "1"), In("b", Set.empty))).value shouldBe Query.Nothing
    ChromaQueries.translate(Or(All, Equals("a", "1"))).value shouldBe Query.Everything
    ChromaQueries.translate(Or(In("b", Set.empty), Equals("a", "1"))).value shouldBe Query.Where(
      ujson.Obj("a" -> ujson.Obj("$eq" -> "1"))
    )
  }

  it should "refuse unsupported filters with ValidationError" in {
    val unsupported: Seq[MetadataFilter] = Seq(
      HasKey("lang"),
      Not(HasKey("lang")),
      Contains("path", "abc"),
      Not(Contains("path", "abc")),
      Gt("rank", 1.0),
      Gte("rank", 1.0),
      Lt("rank", 1.0),
      Lte("rank", 1.0),
      CompareInteger("count", Comparison.Gt, 1L),
      CompareTime("at", Comparison.Gte, Instant.EPOCH),
      ContainsAny("tags", Set("scala")),
      ContainsAll("tags", Set("scala")),
      And(Equals("a", "1"), HasKey("b")),
      Or(Equals("a", "1"), Contains("b", "x")),
      Not(Gt("rank", 1.0))
    )
    unsupported.foreach { f =>
      withClue(s"filter=$f: ") {
        ChromaQueries.translate(f).left.value shouldBe a[ValidationError]
      }
    }
  }

  it should "reject user metadata using reserved internal keys or chroma:document" in {
    ChromaQueries.encodeMetadata(Map(ChromaQueries.SeqField -> "1"), Some("hi"), 1L).left.value shouldBe a[
      ValidationError
    ]
    ChromaQueries.encodeMetadata(Map(ChromaQueries.HasContentField -> "0"), None, 1L).left.value shouldBe a[
      ValidationError
    ]
    ChromaQueries.encodeMetadata(Map(ChromaQueries.ChromaDocumentKey -> "text"), None, 1L).left.value shouldBe a[
      ValidationError
    ]
  }

  it should "refuse reserved internal keys and chroma:document in filters" in {
    val reserved: Seq[MetadataFilter] = Seq(
      Equals(ChromaQueries.HasContentField, "0"),
      Equals(ChromaQueries.SeqField, "1"),
      Equals("_llm4s_custom", "x"),
      Equals(ChromaQueries.ChromaDocumentKey, "hello"),
      In(ChromaQueries.HasContentField, Set("0", "1")),
      In(ChromaQueries.HasContentField, Set.empty),
      Not(Equals(ChromaQueries.HasContentField, "0")),
      Not(In(ChromaQueries.SeqField, Set("1"))),
      Not(In(ChromaQueries.SeqField, Set.empty)),
      Not(Equals(ChromaQueries.ChromaDocumentKey, "hello")),
      And(Equals("lang", "en"), Equals(ChromaQueries.HasContentField, "0")),
      Or(Equals("lang", "en"), Equals(ChromaQueries.ChromaDocumentKey, "x"))
    )
    reserved.foreach { f =>
      withClue(s"filter=$f: ") {
        ChromaQueries.translate(f).left.value shouldBe a[ValidationError]
      }
    }
  }
}
