package org.llm4s.llmconnect.caching

import org.llm4s.error.ValidationError
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.config.EmbeddingModelConfig
import org.llm4s.llmconnect.caching.guide.CachingGuideSnippets
import org.llm4s.llmconnect.caching.guide.CachingGuideSnippets.Observing.{ collectingTracing, describe }
import org.llm4s.llmconnect.caching.guide.CachingGuideSnippets.OwnStorage.MapEmbeddingCache
import org.llm4s.llmconnect.model._
import org.llm4s.llmconnect.provider.EmbeddingProvider
import org.llm4s.model.ModelRegistryService
import org.llm4s.testutil.GuideMirror
import org.llm4s.trace.TraceEvent
import org.llm4s.types.Result
import org.scalatest.{ EitherValues, OptionValues }
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.time.{ Clock, Instant, ZoneId }
import java.util.concurrent.atomic.AtomicInteger
import scala.collection.mutable.ListBuffer
import scala.concurrent.duration._

/**
 * The snippets of `docs/guide/caching.md`, compiled and run as written against stand-in clients (no network).
 *
 * If a snippet stops compiling or an assertion fails, the guide is teaching something that no longer works:
 * change the guide and this spec together. The blocks themselves are in [[guide.CachingGuideSnippets]], each
 * with only the imports the guide shows for it; the assertions here pin what the surrounding prose claims. The stand-ins at the bottom replace the
 * real provider clients, which the guide's snippets receive as `baseClient` and `embeddingClient`.
 */
@org.llm4s.tags.DocsSpec
class CachingGuideSpec extends AnyWordSpec with Matchers with EitherValues with OptionValues {

  private given ModelRegistryService = org.llm4s.model.ModelRegistryTestSupport.defaultService()

  "docs/guide/caching.md" should {
    "show every block this spec runs, as written" in {
      GuideMirror.missingFromPage(
        "docs/guide/caching.md",
        "modules/core/src/test/scala/org/llm4s/llmconnect/caching/guide/CachingGuideSnippets.scala"
      ) shouldBe empty
    }
  }

  // ----------------------------------------------------------------------------------------------------

  private val ModelA = EmbeddingModelConfig(ModelName("test-embedding"), 3)

  private def request(model: String, purpose: InputPurpose): EmbeddingRequest =
    EmbeddingRequest(Seq("unused"), EmbeddingModelConfig(ModelName(model), 3), purpose)

  private def conversation(text: String): Conversation = Conversation.userOnly(text).value

  private def cacheConfig(threshold: Double, ttl: FiniteDuration = 1.hour, maxSize: Int = 1000): CacheConfig =
    CacheConfig.create(threshold, ttl, maxSize).value

  "the embedding cache (section 3)" should {
    "serve repeated texts from the cache and batch the misses into one call" in {
      val base  = new FakeEmbeddingClient
      val stats = CachingGuideSnippets.embeddingCache(base).value.value

      base.calls.get shouldBe 2 // one call for [hello, world], one for [again]
      base.requests.map(_.input) shouldBe List(Seq("hello", "world"), Seq("again"))
      stats.size shouldBe 3
      stats.hits shouldBe 1
      stats.misses shouldBe 3
      stats.totalRequests shouldBe 4
      stats.hitRatePercent shouldBe 25.0
    }

    "cache a query apart from a document with the same text" in {
      val base  = new FakeEmbeddingClient
      val stats = CachingGuideSnippets.queryCache(base).value.value

      base.calls.get shouldBe 2
      base.requests.map(_.purpose) shouldBe List(InputPurpose.Query, InputPurpose.Document)
      stats.size shouldBe 2
      stats.hits shouldBe 1
      stats.misses shouldBe 2
    }

    "give the key function the text and its request, with the model name and the purpose" in {
      val seen = ListBuffer.empty[(String, String, InputPurpose)]
      val cached = CachedEmbeddingClient(
        new FakeEmbeddingClient,
        InMemoryEmbeddingCache.create().value,
        (text, request) => {
          seen += ((text, request.model.name.asString, request.purpose)); CacheKeyGenerator.embeddingKey(text, request)
        }
      )
      cached.embed(EmbeddingRequest(Seq("x"), ModelA))
      cached.embed(EmbeddingRequest(Seq("x"), ModelA, InputPurpose.Query))
      seen.toList shouldBe List(
        ("x", "test-embedding", InputPurpose.Document),
        ("x", "test-embedding", InputPurpose.Query)
      )
    }

    "keep a query for model m apart from a document for a model named m#query" in {
      val base   = new FakeEmbeddingClient
      val cached = CachedEmbeddingClient(base, InMemoryEmbeddingCache.create().value)
      cached.embed(EmbeddingRequest(Seq("x"), EmbeddingModelConfig(ModelName("m"), 3), InputPurpose.Query))
      cached.embed(EmbeddingRequest(Seq("x"), EmbeddingModelConfig(ModelName("m#query"), 3)))
      base.calls.get shouldBe 2
    }

    "not let a colon in the text or the model name make two keys collide" in {
      CacheKeyGenerator.embeddingKey("a:b", ModelName("c"), InputPurpose.Document) should not be
        CacheKeyGenerator.embeddingKey("a", ModelName("b:c"), InputPurpose.Document)
    }

    "key on whatever the custom key function says" in {
      val base    = new FakeEmbeddingClient
      val snippet = new CachingGuideSnippets.TenantKey(base)
      base.calls.get shouldBe 1
      snippet.cached.value.cacheStats.value.size shouldBe 1
    }

    "keep tenants apart even when a tenant or a text contains a colon" in {
      val snippet = new CachingGuideSnippets.TenantKey(new FakeEmbeddingClient)
      import snippet.tenantKey
      val doc = InputPurpose.Document
      tenantKey("b:c")("a", request("m", doc)) should not be tenantKey("c")("a:b", request("m", doc))
      tenantKey("t")("a:b", request("c", doc)) should not be tenantKey("t")("a", request("b:c", doc))
      tenantKey("t")("x", request("m", doc)) shouldBe tenantKey("t")("x", request("m", doc))
      tenantKey("t")("x", request("m", doc)) should not be tenantKey("u")("x", request("m", doc))
      tenantKey("t")("x", request("m", doc)) should not be tenantKey("t")("x", request("m", InputPurpose.Query))
    }

    "expire an entry strictly after its TTL, counting the expired read as a miss" in {
      val clock = new MovableClock
      val start = clock.now
      val cache = InMemoryEmbeddingCache.create(maxSize = 10, ttl = Some(10.seconds), clock = clock).value
      cache.put("k", Seq(1.0))

      clock.now = start.plusMillis(10000L) // exactly the TTL: still valid
      cache.get("k") shouldBe Right(Some(Seq(1.0)))
      clock.now = start.plusMillis(10001L) // past it: gone, and removed
      cache.get("k") shouldBe Right(None)
      cache.stats() shouldBe Some(CacheStats(size = 0, hits = 1L, misses = 1L))
    }

    "evict the least recently used entry, and a read counts as a use" in {
      val cache = InMemoryEmbeddingCache.create(maxSize = 2, ttl = None).value
      cache.put("a", Seq(1.0))
      cache.put("b", Seq(2.0))
      cache.get("a") // a is now the most recently used
      cache.put("c", Seq(3.0))

      cache.get("a").value shouldBe defined
      cache.get("b").value shouldBe None
      cache.get("c").value shouldBe defined
    }

    "forget everything, statistics included, on clearCache" in {
      val base   = new FakeEmbeddingClient
      val cached = CachedEmbeddingClient(base, InMemoryEmbeddingCache.create().value)
      cached.embed(EmbeddingRequest(Seq("x"), ModelA))
      cached.clearCache() shouldBe Right(())

      cached.cacheStats.value.size shouldBe 0
      cached.cacheStats.value.totalRequests shouldBe 0
      cached.embed(EmbeddingRequest(Seq("x"), ModelA))
      base.calls.get shouldBe 2
    }

    "send a text repeated inside one request once, while the statistics count every lookup" in {
      val base   = new FakeEmbeddingClient
      val cached = CachedEmbeddingClient(base, InMemoryEmbeddingCache.create().value)
      cached.embed(EmbeddingRequest(Seq("a", "a", "b"), ModelA)).value.embeddings should have size 3

      base.requests.map(_.input) shouldBe List(Seq("a", "b"))
      cached.cacheStats.value.size shouldBe 2
      cached.cacheStats.value.misses shouldBe 3
    }

    "work with a backend of your own" in {
      val base   = new FakeEmbeddingClient
      val cached = CachedEmbeddingClient(base, new MapEmbeddingCache)
      cached.embed(EmbeddingRequest(Seq("x"), ModelA))
      cached.embed(EmbeddingRequest(Seq("x"), ModelA))
      base.calls.get shouldBe 1
      cached.cacheStats.value.hits shouldBe 1
    }

    "wrap in an EmbeddingClient where one is required" in {
      val base   = new FakeEmbeddingClient
      val client = CachingGuideSnippets.asEmbeddingClient(base).value
      client.embed(EmbeddingRequest(Seq("x"), ModelA))
      client.embed(EmbeddingRequest(Seq("x"), ModelA))
      base.calls.get shouldBe 1
    }

    "not cache a failure" in {
      val base   = new FakeEmbeddingClient
      val cached = CachedEmbeddingClient(base, InMemoryEmbeddingCache.create().value)
      base.failing = true
      cached.embed(EmbeddingRequest(Seq("x"), ModelA)).isLeft shouldBe true
      base.failing = false
      cached.embed(EmbeddingRequest(Seq("x"), ModelA)).isRight shouldBe true
      base.calls.get shouldBe 2
    }
  }

  "CacheConfig (section 4)" should {
    "build from its three fields" in {
      val config = CachingGuideSnippets.config().value
      config.similarityThreshold shouldBe 0.95
      config.ttl shouldBe 5.minutes
      config.maxSize shouldBe 100
    }

    "default maxSize to 1000" in {
      CacheConfig.create(0.9, 1.hour).value.maxSize shouldBe 1000
    }

    "report every violated constraint together" in {
      val message = CacheConfig.create(1.5, 0.seconds, 0).left.value.message
      message should include("similarityThreshold must be between 0.0 and 1.0")
      message should include("ttl must be positive")
      message should include("maxSize must be positive")
    }

    "name CacheConfig as the field and give each violated constraint as its own violation (#4077)" in {
      CacheConfig.create(1.5, 0.seconds, 0) match {
        case Left(error: ValidationError) =>
          error.field shouldBe "CacheConfig"
          error.violations shouldBe List(
            "similarityThreshold must be between 0.0 and 1.0",
            "ttl must be positive",
            "maxSize must be positive"
          )
        case other => fail(s"expected a ValidationError, got $other")
      }
    }

    "reject a NaN or infinite similarityThreshold" in {
      CacheConfig.create(Double.NaN, 1.second).left.value.message should include(
        "similarityThreshold must be between 0.0 and 1.0"
      )
      CacheConfig.create(Double.PositiveInfinity, 1.second).isLeft shouldBe true
      CacheConfig.create(Double.NegativeInfinity, 1.second).isLeft shouldBe true
    }

    "accept the boundaries 0.0 and 1.0" in {
      CacheConfig.create(0.0, 1.second).isRight shouldBe true
      CacheConfig.create(1.0, 1.second).isRight shouldBe true
    }
  }

  "the semantic cache (section 4)" should {
    def fixture(threshold: Double = 0.9, embedder: FakeEmbeddingClient = new FakeEmbeddingClient) = {
      val llm             = new FakeLLMClient
      val (tracing, seen) = collectingTracing()
      val clock           = new MovableClock
      val client          = CachingGuideSnippets.ttlClock(llm, embedder, tracing, cacheConfig(threshold), clock)
      (client, llm, embedder, seen, clock)
    }

    "build with the constructor the sample uses" in {
      val (tracing, _) = collectingTracing()
      val client =
        CachingGuideSnippets.semanticCache(new FakeLLMClient, new FakeEmbeddingClient, tracing, cacheConfig(0.9))
      client.complete(conversation("hello")).value.content shouldBe "answer 1"
    }

    "answer an identical request from the cache, without calling the model" in {
      val (client, llm, _, seen, _) = fixture()
      val first                     = client.complete(conversation("What is the capital of France?")).value
      val second                    = client.complete(conversation("What is the capital of France?")).value

      llm.calls.get shouldBe 1
      second shouldBe first
      seen().map(describe) shouldBe List("miss: low_similarity", "hit, similarity 1.000 >= 0.900")
    }

    "count a similarity exactly at the threshold as a hit" in {
      // An identical unit vector has cosine similarity exactly 1.0, and 1.0 is a valid threshold.
      val embedder               = new FakeEmbeddingClient(Map("x" -> Seq(1.0, 0.0, 0.0)))
      val (client, llm, _, _, _) = fixture(threshold = 1.0, embedder = embedder)
      client.complete(conversation("x"))
      client.complete(conversation("x"))
      llm.calls.get shouldBe 1
    }

    "answer a similar request when its embedding is close enough" in {
      val embedder = new FakeEmbeddingClient(
        Map(
          "capital of France" -> Seq(1.0, 0.0, 0.0),
          "France's capital"  -> Seq(0.99, 0.1, 0.0) // cosine similarity about 0.995 with the first
        )
      )
      val (client, llm, _, _, _) = fixture(threshold = 0.95, embedder = embedder)
      client.complete(conversation("What is the capital of France?"))
      client.complete(conversation("Tell me France's capital"))
      llm.calls.get shouldBe 1
    }

    "miss for a different question" in {
      val embedder = new FakeEmbeddingClient(Map("France" -> Seq(1.0, 0.0, 0.0), "Germany" -> Seq(0.0, 1.0, 0.0)))
      val (client, llm, _, seen, _) = fixture(embedder = embedder)
      client.complete(conversation("capital of France"))
      client.complete(conversation("capital of Germany"))
      llm.calls.get shouldBe 2
      seen().map(describe) shouldBe List("miss: low_similarity", "miss: low_similarity")
    }

    "miss when the options differ, and report why" in {
      val (client, llm, _, seen, _) = fixture()
      client.complete(conversation("hello"))
      client.complete(conversation("hello"), CompletionOptions(temperature = Some(0.9)))
      llm.calls.get shouldBe 2
      seen().map(describe) shouldBe List("miss: low_similarity", "miss: options_mismatch")
    }

    "ignore an entry older than the TTL, and report why" in {
      val (client, llm, _, seen, clock) = fixture()
      client.complete(conversation("hello"))
      clock.now = clock.now.plusSeconds(2.hours.toSeconds)
      client.complete(conversation("hello"))
      llm.calls.get shouldBe 2
      seen().map(describe) shouldBe List("miss: low_similarity", "miss: ttl_expired")
    }

    "keep an entry exactly the TTL old, and expire it a nanosecond later" in {
      val (client, llm, _, seen, clock) = fixture()
      val start                         = clock.now
      client.complete(conversation("hello"))
      clock.now = start.plusSeconds(1.hour.toSeconds)
      client.complete(conversation("hello"))
      llm.calls.get shouldBe 1
      clock.now = start.plusSeconds(1.hour.toSeconds).plusNanos(1)
      client.complete(conversation("hello"))
      llm.calls.get shouldBe 2
      seen().map(describe).last shouldBe "miss: ttl_expired"
    }

    "bypass the cache for streaming, and not fill it" in {
      val (client, llm, _, seen, _) = fixture()
      client.streamComplete(conversation("hello"), CompletionOptions())(_ => ()).isRight shouldBe true
      client.complete(conversation("hello"))
      llm.calls.get shouldBe 2
      seen().map(describe) shouldBe List("miss: low_similarity")
    }

    "not cache a failed model call" in {
      val (client, llm, _, _, _) = fixture()
      llm.failing = true
      client.complete(conversation("hello")).isLeft shouldBe true
      llm.failing = false
      client.complete(conversation("hello")).isRight shouldBe true
      llm.calls.get shouldBe 2
    }

    "skip the cache, silently, when the embedding call fails" in {
      val embedder = new FakeEmbeddingClient
      embedder.failing = true
      val (client, llm, _, seen, _) = fixture(embedder = embedder)
      client.complete(conversation("hello")).isRight shouldBe true
      client.complete(conversation("hello")).isRight shouldBe true
      llm.calls.get shouldBe 2
      seen() shouldBe empty
    }

    "bypass the cache for a conversation with tool turns, so a tool loop is never served a stale step" in {
      // Only user and system text is embedded, so these two would be the same cache key; tool turns bypass.
      val embedder = new FakeEmbeddingClient(
        Map(
          "thinking" -> Seq(1.0, 0.0, 0.0),
          "other"    -> Seq(0.0, 1.0, 0.0),
          "alpha"    -> Seq(1.0, 0.0, 0.0),
          "beta"     -> Seq(0.0, 1.0, 0.0)
        )
      )
      val (client, llm, _, _, _) = fixture(embedder = embedder)
      val first =
        Conversation(
          Seq(UserMessage("what is 2+2"), AssistantMessage("thinking"), ToolMessage("alpha", ToolCallId("call-1")))
        )
      val second =
        Conversation(
          Seq(UserMessage("what is 2+2"), AssistantMessage("other"), ToolMessage("beta", ToolCallId("call-1")))
        )
      client.complete(first)
      client.complete(second)
      llm.calls.get shouldBe 2
      embedder.calls.get shouldBe 0
    }

    "bypass the cache for a conversation with an assistant turn: its text is not compared" in {
      val embedder = new FakeEmbeddingClient(Map("thinking" -> Seq(1.0, 0.0, 0.0), "other" -> Seq(0.0, 1.0, 0.0)))
      val (client, llm, _, _, _) = fixture(embedder = embedder)
      client.complete(Conversation(Seq(UserMessage("what is 2+2"), AssistantMessage("thinking"), UserMessage("and?"))))
      client.complete(Conversation(Seq(UserMessage("what is 2+2"), AssistantMessage("other"), UserMessage("and?"))))
      llm.calls.get shouldBe 2
      embedder.calls.get shouldBe 0
    }

    "evict the least recently used entry beyond maxSize" in {
      val embedder = new FakeEmbeddingClient(
        Map("one" -> Seq(1.0, 0.0, 0.0), "two" -> Seq(0.0, 1.0, 0.0), "three" -> Seq(0.0, 0.0, 1.0))
      )
      val llm          = new FakeLLMClient
      val (tracing, _) = collectingTracing()
      val client =
        CachingGuideSnippets.ttlClock(llm, embedder, tracing, cacheConfig(0.9, maxSize = 2), new MovableClock)

      client.complete(conversation("one"))
      client.complete(conversation("two"))
      client.complete(conversation("one"))   // a hit: "one" is now the most recently used
      client.complete(conversation("three")) // evicts "two"
      llm.calls.get shouldBe 3

      client.complete(conversation("one")) // still cached
      llm.calls.get shouldBe 3
      client.complete(conversation("two")) // was evicted
      llm.calls.get shouldBe 4
    }
  }

  // ---- stand-ins for the real clients ---------------------------------------------------------------

  /** Embeds a text as the vector of the first table entry whose key it contains, else a fixed vector. */
  private class FakeEmbeddingClient(table: Map[String, Seq[Double]] = Map.empty) extends EmbeddingProvider {
    val calls                      = new AtomicInteger(0)
    val requests                   = ListBuffer.empty[EmbeddingRequest]
    @volatile var failing: Boolean = false

    override def embed(request: EmbeddingRequest): Result[EmbeddingResponse] = {
      calls.incrementAndGet()
      requests.synchronized(requests += request)
      if (failing) Left(org.llm4s.error.ProcessingError("fake", "embedding service down"))
      else
        Right(
          EmbeddingResponse(
            request.input.map(text =>
              table.collectFirst { case (key, vector) if text.contains(key) => vector }.getOrElse(Seq(0.0, 0.0, 1.0))
            )
          )
        )
    }
  }

  /** Answers "answer N" for its Nth model call. */
  private class FakeLLMClient extends LLMClient {
    val calls                      = new AtomicInteger(0)
    @volatile var failing: Boolean = false

    private def answer(): Result[Completion] = {
      val n = calls.incrementAndGet()
      if (failing) Left(org.llm4s.error.ProcessingError("fake", "model down"))
      else
        Right(
          Completion(
            id = s"id-$n",
            created = Instant.EPOCH,
            model = ModelName("fake-model"),
            message = AssistantMessage(s"answer $n"),
            usage = None
          )
        )
    }

    override def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] = answer()
    override def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] = answer()
    override def contextWindow: Int       = 4096
    override def reserveCompletion: Int   = 100
    override def validate(): Result[Unit] = Right(())
    override def close(): Unit            = ()
  }

  private class MovableClock extends Clock {
    var now: Instant                           = Instant.parse("2026-01-01T10:00:00Z")
    override def getZone: ZoneId               = ZoneId.of("UTC")
    override def withZone(zone: ZoneId): Clock = this
    override def instant(): Instant            = now
  }
}
