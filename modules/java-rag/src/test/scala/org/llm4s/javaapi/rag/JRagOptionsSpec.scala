package org.llm4s.javaapi.rag

import org.llm4s.testutil.TestTimeLimit
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.file.{ Files, Path }
import java.util.Comparator
import scala.jdk.CollectionConverters.*

/**
 * `JRag`'s query options (#3022), builder options and sync (#3021), driven through `JRagCheck`'s Java source over the
 * word-count embeddings and the echoing model.
 */
class JRagOptionsSpec extends AnyFlatSpec with TestTimeLimit with Matchers {

  import RagFakes.*

  private def withTempDir[A](body: Path => A): A = {
    val dir = Files.createTempDirectory("jrag-options")
    try body(dir)
    finally Files.walk(dir).sorted(Comparator.reverseOrder()).forEach(p => Files.deleteIfExists(p): Unit)
  }

  /** A model that scores every document it is asked to rerank 0.9, as the LLM reranker reads a reply. */
  final class Scorer extends org.llm4s.llmconnect.LLMClient {
    import org.llm4s.llmconnect.model.*
    override def complete(conversation: Conversation, options: CompletionOptions): org.llm4s.types.Result[Completion] =
      Right(
        Completion(
          "id",
          java.time.Instant.EPOCH,
          org.llm4s.types.ProviderModelTypes.ModelName("scorer"),
          AssistantMessage("[0.9]")
        )
      )
    override def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): org.llm4s.types.Result[Completion] = complete(conversation, options)
    override def contextWindow: Int     = 4096
    override def reserveCompletion: Int = 512
  }

  "JRag's query options" should "filter, cap, threshold and answer without the model from Java (#3022)" in {
    val model = new EchoingLlm()
    JRagCheck.queryOptions(embeddings(), llm(model)).asScala shouldBe Seq(
      "pets:[cats, dogs]",
      "english pets:[cats]",
      "not pets:[scala]",
      "top1:[cats]",
      "close only:[cats]",
      "none:No idea. sources:0 usage:false",
      "invalid:VALIDATION",
      "null:VALIDATION"
    )
    // the no-context answer asked no model
    model.conversations shouldBe empty
  }

  it should "refuse a filter with a null key or value, naming it" in {
    val rag = JRag.builder().embeddings(embeddings()).build().get()
    try
      for (bad <- Seq(JRagFilter.equalTo(null, "x"), JRagFilter.hasKey("a").and(null), JRagFilter.in("k", null))) {
        val error = rag.search("cat", JRagQueryOptions.defaults().filter(bad)).getError()
        error.getKind shouldBe org.llm4s.javaapi.LlmErrorKind.VALIDATION
        error.getMessage should include("filter")
      }
    finally rag.close()
  }

  "JRagBuilder" should "build with each chunking, fusion and reranker option, and refuse bad values (#3021)" in {
    JRagCheck.builderOptions(embeddings(), llm(), llm(new Scorer)).asScala shouldBe Seq(
      // SIMPLE at 10 characters splits the sentence in three
      "3:[cats, cats, cats]",
      "1:[cats]",
      "1:[cats]",
      // RRF with k = 0, which scores each hit 1 / rank, as FusionStrategy.RRF accepts
      "1:[cats]",
      "1:[cats]",
      "1:[cats]",
      "1:[cats]",
      "1:[cats]",
      "bad weights:VALIDATION",
      "bad k:VALIDATION",
      "bad candidates:VALIDATION",
      "no strategy:VALIDATION",
      "llm reranker without llm:CONFIGURATION"
    )
  }

  it should "show the new options in toString" in {
    val text = JRag.builder().fusion(JRagFusion.weighted(0.7, 0.3)).reranker(JRagReranker.cohere("m").candidates(9))
    text.toString should include("fusion=JRagFusion(weighted 0.7/0.3)")
    text.toString should include("reranker=JRagReranker(cohere m, 9 candidates)")
  }

  "JRag.sync" should
    "sync a directory into a SQLite store, remembering across pipelines what it synced, and count from the store" in
    withTempDir { dir =>
      val docs = Files.createDirectory(dir.resolve("docs"))
      JRagCheck.sync(embeddings(), docs, dir.resolve("store.db")).asScala shouldBe Seq(
        "first:2 added, 0 updated, 0 deleted, 0 unchanged, 0 failed",
        // the counts read the store, so a pipeline opened again sees what the first indexed
        "reopened:2/2/2",
        "again:0 added, 0 updated, 0 deleted, 2 unchanged, 0 failed",
        "changed:1 added, 1 updated, 1 deleted, 0 unchanged, 0 failed",
        "documents:2",
        "missing:VALIDATION",
        "blank source:VALIDATION"
      )
      Files.exists(dir.resolve("store-registry.db")) shouldBe true
    }

  "RagBuilds.registryPathFor" should "name the registry beside the store, as the keyword index is named" in {
    RagBuilds.registryPathFor("/data/docs.db") shouldBe new java.io.File("/data", "docs-registry.db").getPath
    RagBuilds.registryPathFor("docs") shouldBe "docs-registry.db"
  }

  "JEmbeddingProvider" should "carry the embedding usage the client's provider reported (#3021)" in {
    import org.llm4s.llmconnect.model.{ EmbeddingRequest, EmbeddingResponse, EmbeddingUsage }
    val provider = new WordEmbeddings(
      Some(request => Right(EmbeddingResponse(request.input.map(vector), usage = Some(EmbeddingUsage(7, 7)))))
    )
    val client = embeddings(provider)
    client.embed(java.util.List.of("cat")).get().usage().get().promptTokens() shouldBe 7
    new JEmbeddingProvider(client).embed(EmbeddingRequest(Seq("cat"), Model)).map(_.usage) shouldBe
      Right(Some(EmbeddingUsage(7, 7)))
    // a provider that reports none
    embeddings().embed(java.util.List.of("cat")).get().usage().isPresent shouldBe false
  }

  "JRag's options forms" should "pass the options through ask with history and both askStream forms" in {
    val model = new EchoingLlm()
    val rag   = JRag.builder().embeddings(embeddings()).llm(llm(model)).build().get()
    try {
      rag.ingestText("The cat sat on the mat.", "cats", java.util.Map.of("kind", "pet")).get()
      rag.ingestText("The dog chewed a bone.", "dogs", java.util.Map.of("kind", "toy")).get()
      val pets = JRagQueryOptions.defaults().filter(JRagFilter.equalTo("kind", "pet"))
      rag.ask("cat dog", pets, java.util.List.of()).get().sources.asScala.map(_.documentId) shouldBe Seq("cats")

      val heard = new java.util.concurrent.CopyOnWriteArrayList[String]()
      def listener: JRagStreamListener = new JRagStreamListener {
        override def onSources(sources: java.util.List[JRagSource]): Unit =
          sources.forEach(s => heard.add(s.documentId): Unit)
        override def onChunk(text: String): Unit = ()
      }
      rag.askStream("cat dog", pets, listener).get().await().isSuccess shouldBe true
      rag.askStream("cat dog", pets, java.util.List.of(), listener).get().await().isSuccess shouldBe true
      heard.asScala.toList shouldBe List("cats", "cats")
    } finally rag.close()
  }

  "JRagFilter" should "convert contains and or, and refuse a null value" in {
    val rag = JRag.builder().embeddings(embeddings()).fusion(JRagFusion.vectorOnly()).build().get()
    try {
      rag.ingestText("The cat sat on the mat.", "cats", java.util.Map.of("kind", "pet")).get()
      rag.ingestText("The dog chewed a bone.", "dogs", java.util.Map.of("kind", "toy")).get()
      def ids(f: JRagFilter) =
        rag.search("cat dog", JRagQueryOptions.defaults().filter(f)).get().asScala.map(_.documentId).toSet
      ids(JRagFilter.contains("kind", "pe")) shouldBe Set("cats")
      ids(JRagFilter.equalTo("kind", "pet").or(JRagFilter.equalTo("kind", "toy"))) shouldBe Set("cats", "dogs")
      rag
        .search("cat", JRagQueryOptions.defaults().filter(JRagFilter.equalTo("kind", null)))
        .getError()
        .getMessage should include("null value")
    } finally rag.close()
  }

  "JRag.sync" should "sync one file under a source id, refuse a null path, and report a document it could not ingest" in
    withTempDir { dir =>
      val file = Files.writeString(dir.resolve("cats.txt"), "The cat sat on the mat.")
      val rag  = JRag.builder().embeddings(embeddings()).build().get()
      try {
        val stats = rag.sync(file, "files").get()
        (stats.added, stats.hasFailures) shouldBe ((1, false))
        rag.sync(null).getError().getKind shouldBe org.llm4s.javaapi.LlmErrorKind.VALIDATION
      } finally rag.close()

      val failing =
        JRag.builder().embeddings(failingEmbeddings(org.llm4s.error.ProcessingError("embed", "down"))).build().get()
      try {
        val stats = failing.sync(dir).get()
        stats.hasFailures shouldBe true
        stats.failures.get(0).documentId.get shouldBe file.toAbsolutePath.toString
        stats.failures.get(0).error.getMessage should include("down")
      } finally failing.close()
    }

  "JRagBuilder" should "build semantic chunking, refuse two zero weights, and close the registry of a build that fails" in
    withTempDir { dir =>
      val semantic = JRag.builder().embeddings(embeddings()).chunking(JRagChunking.SEMANTIC, 200, 20).build().get()
      try semantic.ingestText("The cat sat on the mat.", "cats").get().intValue should be >= 1
      finally semantic.close()

      JRag.builder().embeddings(embeddings()).fusion(JRagFusion.weighted(0, 0)).build().getError().getMessage should
        include("must not both be 0")

      // the registry is opened, then the LLM reranker with no chat client fails the build
      val failed = JRag
        .builder()
        .embeddings(embeddings())
        .store(JRag.sqlite(dir.resolve("s.db")))
        .reranker(JRagReranker.llm())
        .build()
      failed.getError().getKind shouldBe org.llm4s.javaapi.LlmErrorKind.CONFIGURATION
      Files.exists(dir.resolve("s-registry.db")) shouldBe true
    }

  it should "build a Cohere reranker with the configured key, and the configured model unless one is named" in {
    val key = "llm4s.rerank.cohere.apiKey"
    System.setProperty(key, "test-key")
    com.typesafe.config.ConfigFactory.invalidateCaches()
    try
      for (reranker <- Seq(JRagReranker.cohere(), JRagReranker.cohere("rerank-v3.5"))) {
        val rag = JRag.builder().embeddings(embeddings()).reranker(reranker).build().get()
        rag.close()
      }
    finally {
      System.clearProperty(key)
      com.typesafe.config.ConfigFactory.invalidateCaches()
    }
  }
}
