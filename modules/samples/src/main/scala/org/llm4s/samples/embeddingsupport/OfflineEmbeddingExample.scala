package org.llm4s.samples.embeddingsupport

import org.llm4s.config.Llm4sConfig
import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.EmbeddingClient
import org.llm4s.llmconnect.config.EmbeddingModelConfig
import org.llm4s.llmconnect.model.{ EmbeddingRequest, EmbeddingResponse, InputPurpose }
import org.llm4s.model.ModelRegistryService
import org.llm4s.samples.cookbook.BagOfWordsEmbeddings
import org.llm4s.types.Result

import java.util.Locale

/**
 * Embeds five short documents and a query, then ranks the documents by cosine similarity to the query.
 *
 * The embedding model is [[BagOfWordsEmbeddings]], the cookbook's stand-in: it needs no API key and no network, and
 * the same text always gives the same vector, so the output is the same on every run.
 *
 * {{{
 * sbt "samples/runMain org.llm4s.samples.embeddingsupport.OfflineEmbeddingExample"
 * }}}
 *
 * @needs none
 */
object OfflineEmbeddingExample {

  /** One document's place in the ranking: 1 is the closest to the query. */
  final case class Ranked(rank: Int, score: Double, text: String)

  /** What a search returns: the documents' response, the query's vector and the ranking. */
  final case class Search(documents: EmbeddingResponse, query: Seq[Double], ranked: Seq[Ranked])

  val documents: Seq[String] = Seq(
    "Paris is the capital of France.",
    "The Eiffel Tower is in Paris.",
    "Cats sleep for most of the day.",
    "Scala and Java both run on the JVM.",
    "Tokyo is the capital of Japan."
  )

  val query: String = "What is the capital of France?"

  val model: EmbeddingModelConfig = EmbeddingModelConfig(BagOfWordsEmbeddings.Model, BagOfWordsEmbeddings.Dimensions)

  /**
   * A client over the stand-in model. With a real provider, build the client with `Llm4sConfig.embeddings()` and
   * `EmbeddingClient.from` instead, as `EmbeddingExample` does, and set `model` to that provider's model and
   * dimensions; the requests and the ranking stay the same.
   */
  def client(using ModelRegistryService): EmbeddingClient = EmbeddingClient(BagOfWordsEmbeddings.provider)

  /** Cosine similarity of two vectors of the same length; 0 when either is all zeros. */
  def cosine(a: Seq[Double], b: Seq[Double]): Double = {
    val dot   = a.lazyZip(b).map(_ * _).sum
    val norms = math.sqrt(a.map(x => x * x).sum) * math.sqrt(b.map(x => x * x).sum)
    if (norms == 0.0) 0.0 else dot / norms
  }

  /** The texts ranked by similarity of their vectors to `queryVector`, closest first. */
  def rank(texts: Seq[String], vectors: Seq[Seq[Double]], queryVector: Seq[Double]): Seq[Ranked] =
    texts
      .zip(vectors)
      .map((text, vector) => (text, cosine(vector, queryVector)))
      .sortBy((_, score) => -score)
      .zipWithIndex
      .map { case ((text, score), index) => Ranked(index + 1, score, text) }

  /**
   * Embeds the documents in one request as `InputPurpose.Document` and the query as `InputPurpose.Query`, then ranks
   * the documents. The stand-in embeds both alike; providers such as Cohere, Voyage and Jina embed them differently.
   */
  def search(client: EmbeddingClient, texts: Seq[String], question: String): Result[Search] =
    for {
      docs  <- client.embed(EmbeddingRequest(input = texts, model = model, purpose = InputPurpose.Document))
      asked <- client.embed(EmbeddingRequest(input = Seq(question), model = model, purpose = InputPurpose.Query))
      queryVector <- asked.embeddings.headOption.toRight(
        ValidationError("offline embedding example", "the query request returned no vector")
      )
    } yield Search(docs, queryVector, rank(texts, docs.embeddings, queryVector))

  def main(args: Array[String]): Unit = {
    val outcome = for {
      registry <- Llm4sConfig.modelRegistryService()
      result   <- search(client(using registry), documents, query)
    } yield result

    outcome match {
      case Right(result) =>
        println(s"Query: $query")
        println(s"Dimensions: ${result.documents.dim.getOrElse("unknown")}")
        result.ranked.foreach(r => println(String.format(Locale.ROOT, "%d. %.3f  %s", r.rank, r.score, r.text)))
      case Left(error) =>
        println(s"OfflineEmbeddingExample failed: ${error.formatted}")
        sys.exit(1)
    }
  }
}
