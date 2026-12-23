package org.llm4s.rag

import org.llm4s.error.ConfigurationError
import org.llm4s.llmconnect.EmbeddingClient
import org.llm4s.llmconnect.config.EmbeddingModelConfig
import org.llm4s.llmconnect.model.{ EmbeddingRequest, EmbeddingResponse }
import org.llm4s.llmconnect.provider.EmbeddingProvider
import org.llm4s.model.ModelRegistryService
import org.llm4s.rag.loader.{ DocumentLoader, LoadResult }
import org.llm4s.reranker.{ CohereReranker, RerankProviderConfig, RerankRequest, RerankResponse, Reranker }
import org.llm4s.security.Secret
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.atomic.AtomicInteger

/** A build that fails after it created the Cohere reranker closes it, since no `RAG` is returned to close it (#3997). */
class RAGFailedBuildClosesRerankerSpec extends AnyFlatSpec with Matchers {

  private given ModelRegistryService = org.llm4s.model.ModelRegistryTestSupport.defaultService()

  private val model = EmbeddingModelConfig(ModelName("test-model"), 2)

  private val client = EmbeddingClient(new EmbeddingProvider {
    override def embed(request: EmbeddingRequest): Result[EmbeddingResponse] =
      Right(EmbeddingResponse(request.input.map(_ => Seq(1.0, 0.0))))
  })

  private val rerankerConfig =
    Some(RerankProviderConfig(CohereReranker.DEFAULT_BASE_URL, Secret("co-test"), CohereReranker.DEFAULT_MODEL))

  final private class CountingReranker extends Reranker {
    val closed                                                          = new AtomicInteger(0)
    override def rerank(request: RerankRequest): Result[RerankResponse] = Right(RerankResponse(Seq.empty))
    override def close(): Unit                                          = { val _ = closed.incrementAndGet() }
  }

  private def build(config: RAGConfig, reranker: CountingReranker): Result[RAG] =
    RAG.buildWithEmbeddings(config, client, model, () => Right(rerankerConfig), _ => reranker)

  "A failed RAG build" should "close the Cohere reranker when a later step fails" in {
    val reranker = new CountingReranker
    // graph extraction without a graph store: the build fails after the reranker was created
    val config = RAGConfig.default.withCohereReranking().withGraphExtraction()

    build(config, reranker).isLeft shouldBe true
    reranker.closed.get shouldBe 1
  }

  it should "close the Cohere reranker when a pre-configured loader fails" in {
    val reranker = new CountingReranker
    val loader = new DocumentLoader {
      override def load(): Iterator[LoadResult] =
        Iterator.single(LoadResult.ListingFailure("docs", ConfigurationError("cannot list")))
      override def description: String = "a loader that cannot list its documents"
    }
    val config = RAGConfig.default.withCohereReranking().withDocuments(loader)

    build(config, reranker).isLeft shouldBe true
    reranker.closed.get shouldBe 1
  }

  it should "leave the reranker open when the build succeeds" in {
    val reranker = new CountingReranker
    val rag      = build(RAGConfig.default.withCohereReranking(), reranker).fold(e => fail(e.formatted), identity)

    reranker.closed.get shouldBe 0
    rag.close()
    reranker.closed.get shouldBe 1
  }
}
