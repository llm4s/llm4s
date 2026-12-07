package org.llm4s.samples.embeddingsupport

import org.llm4s.config.Llm4sConfig
import org.llm4s.llmconnect.EmbeddingClient
import org.llm4s.samples.cookbook.BagOfWordsEmbeddings
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** Runs the offline embeddings sample against the stand-in model, with no API key and no network. */
class OfflineEmbeddingExampleSpec extends AnyFlatSpec with Matchers with EitherValues {

  private def client: EmbeddingClient = OfflineEmbeddingExample.client(using Llm4sConfig.modelRegistryService().value)

  private def search(texts: Seq[String], question: String) =
    OfflineEmbeddingExample.search(client, texts, question).value

  "OfflineEmbeddingExample.search" should "return one vector per document, each of the stand-in's dimensions" in {
    val result = search(OfflineEmbeddingExample.documents, OfflineEmbeddingExample.query)

    result.documents.embeddings should have size OfflineEmbeddingExample.documents.size.toLong
    all(result.documents.embeddings.map(_.size)) shouldBe BagOfWordsEmbeddings.Dimensions
    result.query should have size BagOfWordsEmbeddings.Dimensions.toLong
  }

  it should "rank first the document that shares the most words with the query" in {
    val texts = Seq("dogs bark at night", "the capital of France is Paris", "rain falls in spring")

    val ranked = search(texts, "capital of France").ranked

    ranked.map(_.rank) shouldBe Seq(1, 2, 3)
    ranked.head.text shouldBe "the capital of France is Paris"
  }

  it should "rank the sample's own documents with the France document first" in {
    val ranked = search(OfflineEmbeddingExample.documents, OfflineEmbeddingExample.query).ranked

    ranked.head.text shouldBe "Paris is the capital of France."
    ranked.map(_.score) shouldBe ranked.map(_.score).sorted(using Ordering[Double].reverse)
  }

  it should "give the same text the same vector every time" in {
    val text = "The Eiffel Tower is in Paris."

    val first  = search(Seq(text), text)
    val second = search(Seq(text), text)

    first.documents.embeddings shouldBe second.documents.embeddings
    first.documents.embeddings.head shouldBe first.query
  }

  "OfflineEmbeddingExample.cosine" should "be 0 when either vector is all zeros" in {
    OfflineEmbeddingExample.cosine(Seq(0.0, 0.0), Seq(1.0, 0.0)) shouldBe 0.0
  }
}
