package org.llm4s.javaapi

import org.llm4s.types.ProviderModelTypes.BaseUrl
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.security.Secret
import org.llm4s.testutil.TestTimeLimit
import org.llm4s.types.ProviderModelTypes.ProviderId

import org.llm4s.error.{
  AuthenticationError,
  CancelledError,
  LLMError,
  NetworkError,
  RateLimitError,
  ServiceError,
  ValidationError
}
import org.llm4s.llmconnect.{ EmbeddingClient, LLMClient }
import org.llm4s.llmconnect.config.{ AnthropicConfig, EmbeddingModelConfig, OllamaConfig, OpenAIConfig }
import org.llm4s.llmconnect.model._
import org.llm4s.llmconnect.provider.EmbeddingProvider
import org.llm4s.model.ModelRegistryService
import org.llm4s.testutil.MockLLMClients.{ FailingMock, SimpleMock }
import org.llm4s.types.Result
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.io.{ ByteArrayOutputStream, PrintStream }
import java.util.concurrent.CompletionException
import scala.collection.mutable.ArrayBuffer
import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters._
import scala.util.Using
import java.time.Instant

/**
 * `docs/guide/java.md`, compiled and run.
 *
 * The Java in the guide is real Java: `HelloLlm4s.java` is the first-call class and `GuideSnippets.java` holds
 * the other blocks, both in `src/test/java`, so sbt compiles them with javac against this module's public API. This
 * spec runs them against clients it supplies and pins what the surrounding prose claims. If a block stops
 * compiling or an assertion fails, the guide is teaching something that no longer works: change the guide and
 * these files together.
 */
@org.llm4s.tags.DocsSpec
class JavaGuideSpec extends AnyWordSpec with TestTimeLimit with Matchers {

  // ---- The guide itself: its blocks are read from docs/guide/java.md, so a block cannot drift from the code.

  private val GuideFile = "docs/guide/java.md"

  private lazy val guide: String = GuideDocs.read(GuideFile, GuideFile)

  private def blocksIn(language: String): List[String] = GuideDocs.blocksIn(guide, language)

  private def squash(text: String): String = GuideDocs.squash(text)

  private lazy val javaSources: String = Seq("HelloLlm4s", "GuideSnippets")
    .map(name => squash(GuideDocs.read(GuideFile, s"modules/java-api/src/test/java/org/llm4s/javaapi/$name.java")))
    .mkString("\n")

  /** What a snippet printed. System.out and System.err are process-wide, so the capture is serialised. */
  final private case class Printed(out: String, err: String)

  /**
   * What a stream received, with Windows line endings read as `\n`, since `println` writes the platform's separator.
   * The console log lines of other suites running at the same time (`HH:mm:ss.SSS [thread] LEVEL ...`) are dropped:
   * the redirect is process-wide, so they land here too.
   */
  private def text(stream: ByteArrayOutputStream): String =
    stream
      .toString("UTF-8")
      .replace("\r\n", "\n")
      .split("(?<=\n)")
      .filterNot(_.matches("(?s)\\d{2}:\\d{2}:\\d{2}\\.\\d{3} \\[.*"))
      .mkString

  private def captured(body: => Unit): Printed = JavaGuideSpec.synchronized {
    val out = new ByteArrayOutputStream
    val err = new ByteArrayOutputStream
    val redirect = new AutoCloseable {
      private val (oldOut, oldErr) = (System.out, System.err)
      System.setOut(new PrintStream(out, true, "UTF-8"))
      System.setErr(new PrintStream(err, true, "UTF-8"))
      def close(): Unit = { System.setOut(oldOut); System.setErr(oldErr) }
    }
    Using.resource(redirect)(_ => body)
    Printed(text(out), text(err))
  }

  /** A client that records every conversation it is sent and answers `answer`. */
  private class Recording(answer: String) extends LLMClient {
    val sent: ArrayBuffer[Conversation] = ArrayBuffer.empty
    override def complete(c: Conversation, o: CompletionOptions): Result[Completion] = {
      sent += c
      Right(Completion("id", Instant.EPOCH, ModelName("m"), AssistantMessage(answer)))
    }
    override def streamComplete(c: Conversation, o: CompletionOptions)(f: StreamedChunk => Unit): Result[Completion] =
      complete(c, o)
    override def contextWindow: Int     = 4096
    override def reserveCompletion: Int = 512
  }

  private def failingWith(error: LLMError): LLMClient = new LLMClient {
    override def complete(c: Conversation, o: CompletionOptions): Result[Completion] = Left(error)
    override def streamComplete(c: Conversation, o: CompletionOptions)(f: StreamedChunk => Unit): Result[Completion] =
      Left(error)
    override def contextWindow: Int     = 4096
    override def reserveCompletion: Int = 512
  }

  private def client(underlying: LLMClient): JLlmClient = Llm4s.wrapClient(underlying)

  "The first-call example (HelloLlm4s)" should {

    "create the default client from application.conf, ask one question and print the answer" in {
      val out    = new ByteArrayOutputStream
      val err    = new ByteArrayOutputStream
      val status = HelloLlm4s.run(new PrintStream(out, true, "UTF-8"), new PrintStream(err, true, "UTF-8"))

      // This module's test classpath resolves the default provider to core's canned fixture provider.
      status shouldBe 0
      text(out) shouldBe "fixture reply\n"
      text(err) shouldBe ""
    }
  }

  "The conversation block" should {

    "send the system message and then the user message, in that order, and print the answer" in {
      val recording = new Recording("Because.")
      val printed   = captured(GuideSnippets.conversation(client(recording)))

      printed shouldBe Printed("Because.\n", "")
      recording.sent.map(_.messages.map(m => (m.role.name, m.content))) shouldBe Seq(
        Seq(("system", "You answer in one short sentence."), ("user", "What is a monad?"))
      )
    }
  }

  "The completion-options block" should {

    "send the temperature, token limit and reasoning it sets, and print the answer" in {
      val options = ArrayBuffer.empty[CompletionOptions]
      val capturing = new Recording("Briefly.") {
        override def complete(c: Conversation, o: CompletionOptions): Result[Completion] = {
          options += o
          super.complete(c, o)
        }
      }
      val conversation = ConversationBuilder.create().user("What is a monad?").build()

      captured(GuideSnippets.completionOptions(client(capturing), conversation)) shouldBe Printed("Briefly.\n", "")
      options.toList shouldBe List(
        CompletionOptions(temperature = Some(0.2), maxTokens = Some(512), reasoning = Some(ReasoningEffort.Medium))
      )
      capturing.sent.toList shouldBe List(conversation)
    }
  }

  "The prompt-caching block" should {

    "configure default and custom prompt caches, then clear the cache" in {
      val options = ArrayBuffer.empty[CompletionOptions]
      val capturing = new Recording("Briefly.") {
        override def complete(c: Conversation, o: CompletionOptions): Result[Completion] = {
          options += o
          super.complete(c, o)
        }
      }
      val conversation = ConversationBuilder.create().user("What is a monad?").build()

      captured(GuideSnippets.promptCaching(client(capturing), conversation)) shouldBe Printed(
        "Briefly.\nBriefly.\nBriefly.\n",
        ""
      )

      val sentOptions = options.toList
      sentOptions.size shouldBe 3

      // First call: defaults (system + tools, short TTL)
      sentOptions(0).promptCache shouldBe Some(PromptCache.default)

      // Second call: custom cache (system + conversation, long TTL)
      sentOptions(1).promptCache shouldBe Some(
        PromptCache(
          scope = Set(PromptCache.Scope.System, PromptCache.Scope.Conversation),
          ttl = PromptCache.Ttl.Long
        )
      )

      // Third call: cleared (no prompt cache)
      sentOptions(2).promptCache shouldBe None
    }
  }

  "The whole-reply block" should {

    "print the model, the text, the usage, the cost and each tool call, and return the reply" in {
      val replying = new Recording("unused") {
        override def complete(c: Conversation, o: CompletionOptions): Result[Completion] =
          Right(
            Completion(
              id = "r1",
              created = Instant.EPOCH,
              model = ModelName("gpt-4o-mini-2024-07-18"),
              message = AssistantMessage(
                "Let me look.",
                Seq(ToolCall(ToolCallId("c1"), "weather", ujson.Obj("city" -> "Paris")))
              ),
              usage = Some(TokenUsage(promptTokens = 12, completionTokens = 5, totalTokens = 17)),
              estimatedCost = Some(0.00042)
            )
          )
      }
      val conversation = ConversationBuilder.create().user("Weather in Paris?").build()

      var reply: JCompletion = null
      val printed            = captured { reply = GuideSnippets.wholeReply(client(replying), conversation) }

      printed shouldBe Printed(
        "gpt-4o-mini-2024-07-18: Let me look.\n12 tokens in, 5 out\nabout $0.00042\nwants weather {\"city\":\"Paris\"}\n",
        ""
      )
      reply.id shouldBe "r1"
      reply.usage.get().totalTokens shouldBe 17
    }

    "print only the model and the text when the provider reported no usage, cost or tool call" in {
      captured(
        GuideSnippets.wholeReply(client(new Recording("4")), ConversationBuilder.create().user("q").build())
      ) shouldBe
        Printed("m: 4\n", "")
    }
  }

  /** An embedding client whose provider records each request and embeds each text as `vectors` maps it. */
  private class Embedding(vectors: Map[String, Seq[Double]]) extends EmbeddingProvider {
    val sent: ArrayBuffer[EmbeddingRequest] = ArrayBuffer.empty
    def embed(request: EmbeddingRequest): Result[EmbeddingResponse] = {
      sent += request
      Right(EmbeddingResponse(request.input.map(vectors), metadata = Map("model" -> "text-embedding-3-small")))
    }
    def client: JEmbeddingClient =
      Llm4s.wrapEmbeddingClient(
        EmbeddingClient(this)(using ModelRegistryService.fromModels(Nil)),
        EmbeddingModelConfig(ModelName("text-embedding-3-small"), 1536)
      )
  }

  "The embeddings blocks" should {

    "create the client for the model application.conf names, printing nothing" in {
      var embedder: JEmbeddingClient = null
      captured { embedder = GuideSnippets.defaultEmbedder() } shouldBe Printed("", "")
      // this module's test application.conf names core's canned fixture model
      (embedder.model, embedder.dimensions) shouldBe (("fixture-embed-small", java.util.OptionalInt.of(256)))
    }

    "embed the two sentences as documents in one request and print the model, dimensions and similarity" in {
      val provider = new Embedding(
        Map("The cat sat on the mat." -> Seq(3.0, 4.0), "A kitten was sitting on the rug." -> Seq(4.0, 3.0))
      )
      var similarity = 0.0
      captured { similarity = GuideSnippets.twoSentences(provider.client) } shouldBe
        Printed("text-embedding-3-small, 2 dimensions: similarity 0.96\n", "")
      similarity shouldBe 0.96
      provider.sent.map(r => (r.input, r.purpose)) shouldBe
        Seq((Seq("The cat sat on the mat.", "A kitten was sitting on the rug."), InputPurpose.Document))
    }

    "run against the configured default, end to end" in {
      captured(GuideSnippets.twoSentences(GuideSnippets.defaultEmbedder())) shouldBe
        Printed("fixture-embed-small, 4 dimensions: similarity 1.0\n", "")
    }

    "embed the documents as documents and the query as a query, and print the closest document" in {
      val texts = List("Stocks fell sharply.", "The cat sat on the mat.", "Dogs bark at night.")
      val provider = new Embedding(
        Map(
          "Stocks fell sharply."    -> Seq(0.0, 1.0),
          "The cat sat on the mat." -> Seq(0.9, 0.1),
          "Dogs bark at night."     -> Seq(0.5, 0.5),
          "Where did the cat sit?"  -> Seq(1.0, 0.0)
        )
      )
      var closest = ""
      captured { closest = GuideSnippets.closest(provider.client, texts.asJava) } shouldBe
        Printed("closest: The cat sat on the mat.\n", "")
      closest shouldBe "The cat sat on the mat."
      provider.sent.map(r => (r.input, r.purpose)) shouldBe Seq(
        (texts, InputPurpose.Document),
        (Seq("Where did the cat sit?"), InputPurpose.Query)
      )
    }

    "keep the first document when it is the closest" in {
      val provider =
        new Embedding(Map("a" -> Seq(1.0, 0.0), "b" -> Seq(0.0, 1.0), "Where did the cat sit?" -> Seq(1.0, 0.1)))
      captured(GuideSnippets.closest(provider.client, List("a", "b").asJava)) shouldBe Printed("closest: a\n", "")
    }
  }

  "The reading-a-result block" should {

    "give the same value through get, getOrNull, toOptional, map, flatMap, orElse and toCompletableFuture" in {
      GuideSnippets.readingAResult(client(new SimpleMock("4"))).asScala.toList shouldBe
        List("4", "4", "4", "1", "4!", "4", "4")
    }

    "throw LlmException from get when the call failed" in {
      val thrown = intercept[LlmException](GuideSnippets.readingAResult(client(new FailingMock("network down"))))
      thrown.getMessage should include("network down")
    }
  }

  "The agent-turn block" should {

    "switch over the status, print the history and usage, and continue the conversation" in {
      var next: JAgentResult = null
      val printed            = captured { next = GuideSnippets.agentTurn(client(new SimpleMock("4"))) }
      printed shouldBe Printed("4\nUSER: What is 2+2?\nASSISTANT: 4\n100 tokens in, 50 out\n", "")
      next.messages.asScala.map(_.content) shouldBe Seq("What is 2+2?", "4", "And 3+3?", "4")
    }
  }

  "The restart block" should {

    "continue the conversation of an earlier run over the same file (#4499)" in {
      val directory = java.nio.file.Files.createTempDirectory("java-guide")
      val file      = directory.resolve("chats.db")
      captured(
        GuideSnippets.keptConversation(client(new SimpleMock("Nothing yet")), file)
      ) shouldBe Printed("Nothing yet\n", "")
      val again = FakeLlmClient.replying("The same thing")
      captured(GuideSnippets.keptConversation(again.client(), file)) shouldBe Printed("The same thing\n", "")
      val store = JCheckpointers.sqlite(file).get()
      try {
        val agent = Llm4s.agentBuilder("support", client(new SimpleMock("ok"))).checkpointer(store.checkpointer())
        agent.build().get().run("customer-42", "Bye").get().messages.asScala.map(_.content) shouldBe Seq(
          "What did I ask you before?",
          "Nothing yet",
          "What did I ask you before?",
          "The same thing",
          "Bye",
          "ok"
        )
      } finally store.close()
      TempFiles.delete(directory)
    }
  }

  "The asynchronous-calls blocks" should {

    "run two calls and a turn together, print their answers, then return the time-limited answer" in {
      val agent  = Llm4s.createAgent(FakeLlmClient.replying("plan").client())
      var answer = ""
      val printed = captured {
        answer = GuideSnippets.asynchronous(FakeLlmClient.replying("summary", "summary", "long").client(), agent)
      }
      printed shouldBe Printed("summary / summary / plan\n", "")
      answer shouldBe "long"
    }

    "run the call on the supplied pool" in {
      GuideSnippets.asynchronousOnAPool(FakeLlmClient.replying("4").client()) shouldBe "4"
    }
  }

  "The handling-a-failure block" should {

    "print the answer and nothing else when the call succeeds" in {
      captured(GuideSnippets.handlingAFailure(client(new SimpleMock("4")))) shouldBe Printed("4\n", "")
    }

    "print the message and the retry hint for a recoverable error" in {
      val printed = captured(GuideSnippets.handlingAFailure(client(new FailingMock("network down"))))

      printed.out shouldBe ""
      printed.err.linesIterator.toList shouldBe List("network down", "a retry may succeed")
    }

    "point at the key and not print the retry hint for an authentication failure" in {
      val printed = captured(
        GuideSnippets.handlingAFailure(client(failingWith(AuthenticationError(ProviderId("openai"), "bad key", "401"))))
      )

      printed.err.linesIterator.toList shouldBe List(
        "Authentication failed for openai: bad key",
        "check the API key and the provider section"
      )
    }

    "print the delay a rate limit asks for, or 'a while' when it gives none" in {
      captured(
        GuideSnippets.handlingAFailure(client(failingWith(RateLimitError(ProviderId("openai"), 20.seconds))))
      ).err.linesIterator.toList
        .drop(1) shouldBe List("rate limited; wait 20 s", "a retry may succeed")
      captured(
        GuideSnippets.handlingAFailure(client(failingWith(RateLimitError(ProviderId("openai")))))
      ).err.linesIterator.toList
        .drop(1) shouldBe List("rate limited; wait a while", "a retry may succeed")
    }

    "print the HTTP status of a provider's error response" in {
      captured(
        GuideSnippets.handlingAFailure(client(failingWith(ServiceError(503, ProviderId("openai"), "overloaded"))))
      ).err.linesIterator.toList
        .drop(1) shouldBe List("the provider answered HTTP 503", "a retry may succeed")
    }
  }

  "A failed future" should {
    "carry the LlmException when a failed result is turned into a CompletableFuture" in {
      val future = client(new FailingMock("down")).complete("hi").toCompletableFuture
      val thrown = intercept[CompletionException](future.join())
      thrown.getCause shouldBe a[LlmException]
    }
  }

  "The Java blocks of the guide" should {

    "each appear word for word in the Java the spec compiles" in {
      val javaBlocks = blocksIn("java")
      javaBlocks should not be empty
      javaBlocks.foreach { block =>
        withClue(s"This block of docs/guide/java.md is not in HelloLlm4s.java or GuideSnippets.java:\n$block\n") {
          javaSources should include(squash(block))
        }
      }
    }

    "still include the blocks the spec runs" in {
      val all = blocksIn("java").mkString("\n")
      Seq(
        "Llm4s.createDefaultClient()",
        "ConversationBuilder.create()",
        "JCompletionOptions.builder()",
        "result.toCompletableFuture()",
        "client.completeAsync(",
        "agent.runAsync(",
        "client.withAsyncExecutor(pool)",
        "catch (LlmException e)",
        "e.getKind()",
        "client.completion(conversation)",
        "Llm4s.createDefaultEmbeddingClient()",
        "JEmbeddings.cosineSimilarity(vectors.get(0), vectors.get(1))",
        "JEmbeddingPurpose.QUERY",
        "OllamaConfig.apply(",
        "args.idempotencyKey()",
        "call.idempotencyKey()",
        "import org.llm4s.llmconnect.model.Conversation;"
      ).foreach(marker => all should include(marker))
    }

    "include the agents guide's Java tool block word for word (#1740)" in {
      val agents = GuideDocs.blocksIn(GuideDocs.read(GuideFile, "docs/guide/agents/agent-tools.md"), "java")
      val keyed  = agents.filter(_.contains("idempotencyKey()"))
      keyed should not be empty
      keyed.foreach(block => javaSources should include(squash(block)))
    }
  }

  "The tools' idempotency-key blocks" should {

    "hand an annotated and a lambda tool each call's key when an agent runs them (#1740)" in {
      val seen = new java.util.concurrent.CopyOnWriteArrayList[String]()
      val billing = new GuideSnippets.Billing {
        def charge(cents: Long, idempotencyKey: String): String = { seen.add(s"charge:$cents:$idempotencyKey"); "ch_1" }
        def refund(charge: String, idempotencyKey: String): String = {
          seen.add(s"refund:$charge:$idempotencyKey"); "re_1"
        }
      }
      val calls = List(
        ToolCall(ToolCallId("c1"), "charge", ujson.Obj("cents" -> 5)),
        ToolCall(ToolCallId("c2"), "refund", ujson.Obj("charge" -> "ch_1"))
      )
      val n = new java.util.concurrent.atomic.AtomicInteger(0)
      val model = new Recording("done") {
        override def complete(c: Conversation, o: CompletionOptions): Result[Completion] =
          if (n.getAndIncrement() == 0)
            Right(
              Completion(
                "id",
                Instant.EPOCH,
                ModelName("m"),
                AssistantMessage(text = None, toolCalls = calls)
              )
            )
          else super.complete(c, o)
      }
      GuideSnippets.idempotentTools(client(model), billing).answer().orElseThrow() shouldBe "done"
      val recorded = seen.asScala.toList.sorted
      recorded.map(_.split(":").take(2).mkString(":")) shouldBe List("charge:5", "refund:ch_1")
      val keys = recorded.map(_.split(":")(2))
      keys.foreach(_ should fullyMatch regex "[0-9a-f]{64}")
      keys.distinct should have size 2
    }

    "leave the key empty when the tool runs outside an agent" in {
      val seen = new java.util.concurrent.atomic.AtomicReference[String]("unset")
      val billing = new GuideSnippets.Billing {
        def charge(cents: Long, idempotencyKey: String): String    = { seen.set(idempotencyKey); "ch_1" }
        def refund(charge: String, idempotencyKey: String): String = "re_1"
      }
      val charge = JTool.fromAnnotated(new GuideSnippets.Payments(billing)).get().get(0)
      charge.function.execute(ujson.Obj("cents" -> 5)) shouldBe Right(ujson.Str("ch_1"))
      seen.get() shouldBe null
    }
  }

  "The dependency blocks of the guide" should {

    "name llm4s-java-api with the Scala suffix for Maven and Gradle, and the version placeholder everywhere" in {
      val maven  = blocksIn("xml").mkString
      val gradle = blocksIn("kotlin").mkString
      val sbt    = blocksIn("scala").mkString
      maven should include("<artifactId>llm4s-java-api_3</artifactId>")
      gradle should include("org.llm4s:llm4s-java-api_3:")
      sbt should include(""""org.llm4s" %% "llm4s-java-api"""")
      Seq(maven, gradle, sbt).foreach(_ should include("{{ site.data.project.latest_release }}"))
    }
  }

  "LlmResult, as the guide describes it" should {

    val success: LlmResult[String] = LlmResult.success("4")
    val failure: LlmResult[String] = LlmResult.failure[String](ValidationError.required("q"))

    "run ifSuccess on a success only, run ifFailure on a failure only, and return the result so they chain" in {
      val seen = ArrayBuffer.empty[String]

      val afterSuccess = success.ifSuccess(v => seen += s"ok:$v").ifFailure(e => seen += s"err:${e.getMessage}")
      val afterFailure = failure.ifSuccess(v => seen += s"ok:$v").ifFailure(e => seen += s"err:${e.getMessage}")

      seen.toList shouldBe List("ok:4", s"err:${failure.getError().getMessage}")
      (afterSuccess should be).theSameInstanceAs(success)
      (afterFailure should be).theSameInstanceAs(failure)
    }

    "test with isSuccess and isFailure, and give the error back only for a failure" in {
      (success.isSuccess, success.isFailure) shouldBe (true, false)
      (failure.isSuccess, failure.isFailure) shouldBe (false, true)
      success.getError() shouldBe null
      failure.getError() shouldBe a[LlmException]
    }

    "give null from getOrNull and an empty Optional from toOptional for a failure, and the value for a success" in {
      failure.getOrNull() shouldBe null
      failure.toOptional.isPresent shouldBe false
      success.getOrNull() shouldBe "4"
      success.toOptional.get() shouldBe "4"
    }

    "transform a success with map and pass a failure through" in {
      success.map[Int](_.length).get() shouldBe 1
      failure.map[Int](_.length).isFailure shouldBe true
    }

    "make a future that is already complete, successfully or exceptionally" in {
      success.toCompletableFuture.isDone shouldBe true
      success.toCompletableFuture.join() shouldBe "4"
      failure.toCompletableFuture.isCompletedExceptionally shouldBe true
    }
  }

  "Configuring in code" should {

    "build OpenAI, Ollama and OpenAI-compatible clients from the builders, without a request" in {
      val results = GuideSnippets.builders("sk-test").asScala.toList
      results.map(_.isSuccess) shouldBe List(true, true, true)
      results.foreach(_.get() shouldBe a[JLlmClient])
      // the key a Java caller reads from an unset variable is null: the OpenAI builder names the field it lacks
      GuideSnippets.builders(null).get(0).getError().getMessage shouldBe "Field 'apiKey' is required"
    }

    "build a client for OpenAI, Anthropic and Ollama from the Java entry points, without a request" in {
      val results = GuideSnippets.inCode("sk-test").asScala.toList
      results.map(_.isSuccess) shouldBe List(true, true, true)
      results.foreach(_.get() shouldBe a[JLlmClient])
    }

    "build a client that reports to a MetricsCollector, without a request" in {
      GuideSnippets.withMetrics(org.llm4s.metrics.MetricsCollector.noop).isSuccess shouldBe true
      GuideSnippets.withMetrics(null).isSuccess shouldBe true
    }

    "offer the with methods the guide names" in {
      val openai = OpenAIConfig.apply(Secret("sk-test"), ModelName("gpt-4o-mini"))
      openai.withContextWindow(1000).contextWindow shouldBe 1000
      openai.withReserveCompletion(10).reserveCompletion shouldBe 10
      openai.withBaseUrl(BaseUrl("http://example.test/v1")).baseUrl shouldBe BaseUrl("http://example.test/v1")
      openai.withOrganization("org-1").organization shouldBe Some("org-1")
      AnthropicConfig.apply(Secret("sk-test"), ModelName("m")).withContextWindow(1000).contextWindow shouldBe 1000
      AnthropicConfig.apply(Secret("sk-test"), ModelName("m")).withReserveCompletion(10).reserveCompletion shouldBe 10
      OllamaConfig.apply(ModelName("m"), BaseUrl("http://h")).withContextWindow(1000).contextWindow shouldBe 1000
      OllamaConfig.apply(ModelName("m"), BaseUrl("http://h")).withReserveCompletion(10).reserveCompletion shouldBe 10
    }

    "fail, not throw, for a null config" in {
      val result = Llm4s.createClient(null)
      result.isFailure shouldBe true
      result.getError().error shouldBe a[ValidationError]
    }
  }

  "JLlmClient" should {

    "return a failed result, not throw, for a null query or a null conversation" in {
      val jClient = client(new SimpleMock("unused"))
      val query   = jClient.complete(null.asInstanceOf[String])
      val convo   = jClient.complete(null.asInstanceOf[Conversation])

      query.isFailure shouldBe true
      query.getError().error shouldBe a[ValidationError]
      query.getError().getMessage should include("query")
      convo.isFailure shouldBe true
      convo.getError().getMessage should include("conversation")
    }

    "close the underlying client when it is closed" in {
      val closes = new java.util.concurrent.atomic.AtomicInteger(0)
      val underlying = new LLMClient {
        override def complete(c: Conversation, o: CompletionOptions): Result[Completion] =
          Right(Completion("id", Instant.EPOCH, ModelName("m"), AssistantMessage("ok")))
        override def streamComplete(c: Conversation, o: CompletionOptions)(f: StreamedChunk => Unit) = complete(c, o)
        override def contextWindow: Int                                                              = 4096
        override def reserveCompletion: Int                                                          = 512
        override def close(): Unit = { closes.incrementAndGet(); () }
      }

      Using.resource(client(underlying))(_.complete("hi").isSuccess shouldBe true)

      closes.get() shouldBe 1
    }

    "turn an interruption into a CancelledError with the interrupt flag restored, as the guide says (#1591)" in {
      val interrupted = new LLMClient {
        override def complete(c: Conversation, o: CompletionOptions): Result[Completion] =
          throw new InterruptedException("cancelled")
        override def streamComplete(c: Conversation, o: CompletionOptions)(f: StreamedChunk => Unit) = complete(c, o)
        override def contextWindow: Int                                                              = 4096
        override def reserveCompletion: Int                                                          = 512
      }
      // on a thread of its own, so the restored flag does not leak into other tests
      val result  = new java.util.concurrent.atomic.AtomicReference[LlmResult[String]]()
      val flagSet = new java.util.concurrent.atomic.AtomicReference[java.lang.Boolean](java.lang.Boolean.FALSE)
      val thread = new Thread(() => {
        result.set(client(interrupted).complete("hi"))
        flagSet.set(java.lang.Boolean.valueOf(Thread.currentThread().isInterrupted))
      })
      thread.setDaemon(true)
      thread.start()
      thread.join(20000L)

      thread.isAlive shouldBe false
      result.get().isFailure shouldBe true
      result.get().getError().error shouldBe a[CancelledError]
      result.get().getError().getCause.getMessage shouldBe "cancelled"
      flagSet.get().booleanValue() shouldBe true
    }
  }

  "ConversationBuilder" should {

    "reject a null message at once with NullPointerException" in {
      intercept[NullPointerException](ConversationBuilder.create().system(null))
      intercept[NullPointerException](ConversationBuilder.create().user(null))
      intercept[NullPointerException](ConversationBuilder.create().assistant(null))
    }

    "be immutable: a builder can be extended in two ways without one affecting the other" in {
      val base = ConversationBuilder.create().system("s")
      val a    = base.user("a").build()
      val b    = base.user("b").build()

      base.build().messages.map(_.content) shouldBe Seq("s")
      a.messages.map(_.content) shouldBe Seq("s", "a")
      b.messages.map(_.content) shouldBe Seq("s", "b")
    }

    "send assistant messages in the order they were added" in {
      val recording = new Recording("ok")
      client(recording).complete(
        ConversationBuilder.create().system("be brief").user("hi").assistant("hello").user("2+2").build()
      )

      recording.sent.head.messages.map(m => (m.role.name, m.content)) shouldBe Seq(
        ("system", "be brief"),
        ("user", "hi"),
        ("assistant", "hello"),
        ("user", "2+2")
      )
    }
  }

  "LlmException" should {

    "expose the underlying Throwable of the error as getCause, and null when there is none" in {
      val cause = new java.io.IOException("socket closed")

      val withCause = LlmResult.failure[String](NetworkError("down", Some(cause), "http://x")).getError()
      val without   = LlmResult.failure[String](ValidationError.required("q")).getError()

      (withCause.getCause should be).theSameInstanceAs(cause)
      withCause.error shouldBe a[NetworkError]
      without.getCause shouldBe null
    }
  }
}

object JavaGuideSpec
