package org.llm4s.javaapi.rag

import org.llm4s.javaapi.LlmErrorKind
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.*
import org.llm4s.testutil.TestTimeLimit
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant
import scala.collection.mutable.ArrayBuffer

class JRagQueryTransformerSpec extends AnyFlatSpec with TestTimeLimit with Matchers {

  import RagFakes.*

  private def queries(embedder: WordEmbeddings): Seq[String] =
    embedder.requests.filter(_.purpose == InputPurpose.Query).flatMap(_.input).toSeq

  "JRagBuilder's query transformers" should "append in order without changing earlier builders" in {
    val embedder = new WordEmbeddings()
    val base     = JRag.builder().embeddings(embeddings(embedder)).fusion(JRagFusion.vectorOnly())
    val first    = JRagCheck.queryTransformer(base)
    val second   = first.queryTransformer("remove cat", _.replace("cat ", "")).topK(1)
    base.toString should include("queryTransformers=0")
    first.toString should include("queryTransformers=1")
    second.toString should include("queryTransformers=2")

    for ((builder, expected) <- Seq(base -> "cat", first -> "cat dog", second -> "dog")) {
      val rag = builder.build().get()
      try {
        rag.ingestText("The cat sat on the mat.", "cats").get()
        rag.ingestText("The dog chewed a bone.", "dogs").get()
        embedder.requests.clear()
        val results = rag.search("cat").get()
        queries(embedder) shouldBe Seq(expected)
        if (expected == "dog") results.get(0).documentId shouldBe "dogs"
      } finally rag.close()
    }
  }

  it should "keep the current query when a function returns null or blank" in {
    val embedder = new WordEmbeddings()
    val rag = JRagCheck
      .queryTransformer(JRag.builder().embeddings(embeddings(embedder)))
      .queryTransformer("null", _ => null)
      .queryTransformer("blank", _ => "  ")
      .build()
      .get()
    try {
      rag.ingestText("The dog chewed a bone.", "dogs").get()
      embedder.requests.clear()
      rag.search("cat").isSuccess shouldBe true
      queries(embedder) shouldBe Seq("cat dog")
    } finally rag.close()
  }

  it should "return failed search and ask results when a function throws" in {
    val embedder = new WordEmbeddings()
    val rag = JRag
      .builder()
      .embeddings(embeddings(embedder))
      .llm(llm())
      .queryTransformer("bad", _ => throw new IllegalStateException("transformer broke"))
      .build()
      .get()
    try {
      rag.ingestText("The cat sat on the mat.", "cats").get()
      embedder.requests.clear()
      for (error <- Seq(rag.search("cat").getError(), rag.ask("cat").getError())) {
        error.getKind shouldBe LlmErrorKind.OTHER
        error.getMessage should include("transformer broke")
      }
      queries(embedder) shouldBe empty
    } finally rag.close()
  }

  it should "refuse null arguments at build time, naming the field" in {
    val base = JRag.builder().embeddings(embeddings())
    val invalid = Seq(
      base.queryTransformer(null, q => q) -> "queryTransformer.name",
      base.queryTransformer("name", null) -> "queryTransformer.transform",
      base.llmQueryRewriter(null)         -> "llmQueryRewriter.client"
    )
    for ((builder, field) <- invalid) {
      val error = builder.build().getError()
      error.getKind shouldBe LlmErrorKind.VALIDATION
      error.getMessage should include(field)
    }
  }

  "llmQueryRewriter" should "ask its model for the query to search with" in {
    val embedder = new WordEmbeddings()
    val calls    = ArrayBuffer.empty[Conversation]
    val model = new LLMClient {
      override def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] = {
        calls += conversation
        Right(Completion("id", Instant.EPOCH, ModelName("rewriter"), AssistantMessage("dog bone")))
      }
      override def streamComplete(conversation: Conversation, options: CompletionOptions)(
        onChunk: StreamedChunk => Unit
      ): Result[Completion] = complete(conversation, options)
      override def contextWindow: Int     = 4096
      override def reserveCompletion: Int = 512
    }
    val builder = JRag.builder().embeddings(embeddings(embedder)).fusion(JRagFusion.vectorOnly())
    val rag     = JRagCheck.llmQueryRewriter(builder, llm(model)).build().get()
    try {
      rag.ingestText("The cat sat on the mat.", "cats").get()
      rag.ingestText("The dog chewed a bone.", "dogs").get()
      embedder.requests.clear()
      rag.search("What did it chew?", 1).get().get(0).documentId shouldBe "dogs"
      queries(embedder) shouldBe Seq("dog bone")
      calls should have size 1
      calls.head.messages.last.content shouldBe "What did it chew?"
    } finally rag.close()
  }
}
