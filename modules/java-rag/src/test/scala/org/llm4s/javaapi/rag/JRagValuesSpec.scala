package org.llm4s.javaapi.rag

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.{ ArrayList, List as JList }

/**
 * The value semantics (`equals`, `hashCode`, `toString`) of the three option classes of the Java RAG facade:
 * `JRagFilter`, `JRagFusion` and `JRagReranker` (#3605). A Java user puts them in a `Set`, compares them and logs
 * them, so each is checked here, not only as a search option.
 */
class JRagValuesSpec extends AnyFlatSpec with Matchers {

  private def en: JRagFilter  = JRagFilter.equalTo("lang", "en")
  private def pet: JRagFilter = JRagFilter.contains("kind", "pet")

  // ---- JRagFilter ----

  "JRagFilter" should "be equal, with equal hash codes, when built twice the same way" in {
    val builds: Seq[() => JRagFilter] = Seq(
      () => JRagFilter.equalTo("lang", "en"),
      () => JRagFilter.contains("kind", "pet"),
      () => JRagFilter.hasKey("lang"),
      () => JRagFilter.in("lang", JList.of("en", "de")),
      () => en.and(pet),
      () => en.or(pet),
      () => en.negate(),
      () => en.and(pet.negate()).or(JRagFilter.hasKey("x"))
    )
    builds.foreach { build =>
      val (a, b) = (build(), build())
      a shouldEqual b
      a.hashCode shouldBe b.hashCode
    }
  }

  it should "not be equal when the key, the value or the kind differs" in {
    (JRagFilter.equalTo("lang", "en") should not).equal(JRagFilter.equalTo("language", "en"))
    (JRagFilter.equalTo("lang", "en") should not).equal(JRagFilter.equalTo("lang", "de"))
    (JRagFilter.equalTo("lang", "en") should not).equal(JRagFilter.contains("lang", "en"))
    (JRagFilter.hasKey("lang") should not).equal(JRagFilter.equalTo("lang", "en"))
    (JRagFilter.in("lang", JList.of("en")) should not).equal(JRagFilter.in("lang", JList.of("de")))
    (JRagFilter.in("lang", JList.of("en")) should not).equal(JRagFilter.equalTo("lang", "en"))
  }

  it should "not be equal when the operands of and/or come in another order" in {
    (en.and(pet) should not).equal(pet.and(en))
    (en.or(pet) should not).equal(pet.or(en))
    (en.and(pet) should not).equal(en.or(pet))
    (en.negate() should not).equal(en)
  }

  it should "render each kind in toString" in {
    en.toString shouldBe "lang = en"
    pet.toString shouldBe "kind contains pet"
    JRagFilter.hasKey("lang").toString shouldBe "has lang"
    JRagFilter.in("lang", JList.of("en", "de")).toString shouldBe "lang in [en, de]"
    en.negate().toString shouldBe "not lang = en"
    en.and(pet).toString shouldBe "(lang = en and kind contains pet)"
    en.or(pet).toString shouldBe "(lang = en or kind contains pet)"
  }

  it should "render a nested filter in toString" in {
    val nested = en.and(pet.negate()).or(JRagFilter.in("source", JList.of("faq.md")))
    nested.toString shouldBe "((lang = en and not kind contains pet) or source in [faq.md])"
  }

  it should "copy the values of in(key, values), so changing the collection later changes nothing" in {
    val values = new ArrayList[String](JList.of("en", "de"))
    val filter = JRagFilter.in("lang", values)
    val before = filter.hashCode
    values.add("fr")
    values.remove("en")
    filter.toString shouldBe "lang in [en, de]"
    filter shouldEqual JRagFilter.in("lang", JList.of("en", "de"))
    filter.hashCode shouldBe before
  }

  it should "ignore the order of the values of in(key, values), as a set" in {
    JRagFilter.in("lang", JList.of("en", "de")) shouldEqual JRagFilter.in("lang", JList.of("de", "en"))
    JRagFilter.in("lang", JList.of("en", "en")) shouldEqual JRagFilter.in("lang", JList.of("en"))
  }

  it should "equal itself, and nothing that is not a JRagFilter" in {
    val filter = en.and(pet)
    filter shouldEqual filter
    filter.equals(null) shouldBe false
    filter.equals("a string") shouldBe false
    filter.equals(JRagFusion.rrf()) shouldBe false
  }

  // ---- JRagFusion ----

  "JRagFusion" should "treat rrf() as rrf(60) and tell other constants apart" in {
    JRagFusion.rrf() shouldEqual JRagFusion.rrf(60)
    JRagFusion.rrf().hashCode shouldBe JRagFusion.rrf(60).hashCode
    (JRagFusion.rrf(10) should not).equal(JRagFusion.rrf(60))
  }

  it should "be equal, with equal hash codes, when weighted the same way twice" in {
    JRagFusion.weighted(0.7, 0.3) shouldEqual JRagFusion.weighted(0.7, 0.3)
    JRagFusion.weighted(0.7, 0.3).hashCode shouldBe JRagFusion.weighted(0.7, 0.3).hashCode
    (JRagFusion.weighted(0.7, 0.3) should not).equal(JRagFusion.weighted(0.3, 0.7))
    (JRagFusion.weighted(0.7, 0.3) should not).equal(JRagFusion.weighted(0.7, 0.4))
  }

  it should "tell the strategies apart" in {
    JRagFusion.vectorOnly() shouldEqual JRagFusion.vectorOnly()
    JRagFusion.keywordOnly() shouldEqual JRagFusion.keywordOnly()
    JRagFusion.vectorOnly().hashCode shouldBe JRagFusion.vectorOnly().hashCode
    (JRagFusion.vectorOnly() should not).equal(JRagFusion.keywordOnly())
    (JRagFusion.rrf() should not).equal(JRagFusion.vectorOnly())
    (JRagFusion.rrf() should not).equal(JRagFusion.weighted(0.5, 0.5))
  }

  it should "render each factory in toString" in {
    JRagFusion.rrf().toString shouldBe "JRagFusion(rrf 60)"
    JRagFusion.rrf(10).toString shouldBe "JRagFusion(rrf 10)"
    JRagFusion.weighted(0.7, 0.3).toString shouldBe "JRagFusion(weighted 0.7/0.3)"
    JRagFusion.vectorOnly().toString shouldBe "JRagFusion(vector only)"
    JRagFusion.keywordOnly().toString shouldBe "JRagFusion(keyword only)"
  }

  it should "equal itself, and nothing that is not a JRagFusion" in {
    val fusion = JRagFusion.weighted(0.7, 0.3)
    fusion shouldEqual fusion
    fusion.equals(null) shouldBe false
    fusion.equals("a string") shouldBe false
    fusion.equals(JRagReranker.none()) shouldBe false
  }

  // ---- JRagReranker ----

  "JRagReranker" should "be equal, with equal hash codes, when built twice the same way" in {
    JRagReranker.none() shouldEqual JRagReranker.none()
    JRagReranker.llm() shouldEqual JRagReranker.llm()
    JRagReranker.cohere() shouldEqual JRagReranker.cohere()
    JRagReranker.cohere("rerank-english-v3.0") shouldEqual JRagReranker.cohere("rerank-english-v3.0")
    JRagReranker.cohere("m").candidates(9) shouldEqual JRagReranker.cohere("m").candidates(9)
    JRagReranker.cohere("m").candidates(9).hashCode shouldBe JRagReranker.cohere("m").candidates(9).hashCode
    JRagReranker.none().hashCode shouldBe JRagReranker.none().hashCode
  }

  it should "tell the rerankers, the models and the candidates apart" in {
    (JRagReranker.none() should not).equal(JRagReranker.llm())
    (JRagReranker.llm() should not).equal(JRagReranker.cohere())
    (JRagReranker.cohere() should not).equal(JRagReranker.cohere("rerank-english-v3.0"))
    (JRagReranker.cohere("a") should not).equal(JRagReranker.cohere("b"))
    (JRagReranker.llm() should not).equal(JRagReranker.llm().candidates(9))
    (JRagReranker.llm().candidates(9) should not).equal(JRagReranker.llm().candidates(10))
  }

  it should "render each reranker in toString" in {
    JRagReranker.none().toString shouldBe "JRagReranker(none)"
    JRagReranker.llm().toString shouldBe "JRagReranker(llm)"
    JRagReranker.cohere().toString shouldBe "JRagReranker(cohere)"
    JRagReranker.cohere("m").toString shouldBe "JRagReranker(cohere m)"
    JRagReranker.llm().candidates(5).toString shouldBe "JRagReranker(llm, 5 candidates)"
    JRagReranker.cohere("m").candidates(9).toString shouldBe "JRagReranker(cohere m, 9 candidates)"
  }

  it should "equal itself, and nothing that is not a JRagReranker" in {
    val reranker = JRagReranker.cohere("m").candidates(9)
    reranker shouldEqual reranker
    reranker.equals(null) shouldBe false
    reranker.equals("a string") shouldBe false
    reranker.equals(JRagFusion.rrf()) shouldBe false
  }
}
