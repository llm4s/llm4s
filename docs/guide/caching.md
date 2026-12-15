---
layout: page
title: Caching
description: "Avoid paying twice for the same LLM work in LLM4S: an embedding cache for exact repeats and a semantic cache for model responses."
search_title: "Cache LLM responses and embeddings in Scala"
parent: Calling Models
nav_order: 112
grand_parent: User Guide
type: guide
---

# Caching Responses and Embeddings
{: .no_toc }

Avoid paying twice for the same work: an embedding cache for exact repeats, and a semantic cache for model responses.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

## 1. What is available

Both caches live in `llm4s-core`, package `org.llm4s.llmconnect.caching`. With their default backends both keep their entries in memory, inside the object you create, and lose them when the process ends. The completion cache always works that way; the embedding cache takes its storage as an `EmbeddingCache`, and one of your own (see [Your own storage](#your-own-storage)) can keep vectors in a shared or persistent store instead.

| | Embedding cache | Completion (semantic) cache |
|---|---|---|
| Class | `CachedEmbeddingClient` with an `EmbeddingCache`, by default `InMemoryEmbeddingCache` | `CachingLLMClient`, which wraps any `LLMClient` |
| A hit needs | the same text, the same model name and the same `InputPurpose` (document or query) | an embedding at least `similarityThreshold` similar, the same `CompletionOptions` on every field that changes the answer, and an entry no older than the TTL |
| Configured with | `InMemoryEmbeddingCache.create(maxSize = 10000, ttl = None)` | `CacheConfig.create(similarityThreshold, ttl, maxSize = 1000)` |
| Eviction | least recently used, plus the optional TTL | least recently used, plus the TTL |
| Seeing what happened | `cacheStats`, when the backend keeps statistics | `TraceEvent.CacheHit` and `TraceEvent.CacheMiss` sent to your `Tracing` |

There is no configuration-file key for either cache. You construct them in code, and the examples below do exactly that.

## 2. Choosing between them

**The embedding cache is exact, so it is safe.** The same text embedded with the same model for the same purpose gives the same vector, so a cached vector is as good as a fresh one. Use it whenever you embed the same texts more than once: re-indexing documents, repeated queries in a RAG service, evaluation runs.

**The completion cache is approximate, so it can be wrong.** It answers a new question with the stored answer to an earlier, *similar* one. That saves a model call, but:

- It costs one embedding call on every `complete()`, hit or miss, because the prompt has to be embedded to be compared. The cache pays off only if a model call is worth more than that embedding call and your hit rate is high enough.
- A hit can be a false hit: two prompts the embedding model considers close may need different answers.
- A cached answer replaces a fresh sample. If you want a different answer each time, or an answer that depends on the current time, the user or fresh data, do not cache it.

## 3. Caching embeddings

Wrap an `EmbeddingClient` in a `CachedEmbeddingClient` and call `embed` on the wrapper. `InMemoryEmbeddingCache.create` checks its arguments, so it returns a `Result`:

```scala
import org.llm4s.llmconnect.caching.{ CachedEmbeddingClient, InMemoryEmbeddingCache }
import org.llm4s.llmconnect.config.EmbeddingModelConfig
import org.llm4s.llmconnect.model.EmbeddingRequest
import scala.concurrent.duration._
import org.llm4s.types.ProviderModelTypes.ModelName

val model = EmbeddingModelConfig(ModelName("text-embedding-3-small"), 1536)

for {
  cache <- InMemoryEmbeddingCache.create(maxSize = 10000, ttl = Some(1.hour))
  cached = CachedEmbeddingClient(base, cache)
  _ <- cached.embed(EmbeddingRequest(Seq("hello", "world"), model)) // two misses, sent as one batched call
  _ <- cached.embed(EmbeddingRequest(Seq("hello", "again"), model)) // "hello" is served from the cache
} yield cached.cacheStats
```

Here `base` is the `EmbeddingClient` you would use without a cache. A request without a purpose embeds documents (`InputPurpose.Document`), which is what indexing wants. To cache repeated search queries, say so on the request, so that the query is embedded as one and cached apart from a document with the same text:

```scala
import org.llm4s.llmconnect.caching.{ CachedEmbeddingClient, InMemoryEmbeddingCache }
import org.llm4s.llmconnect.config.EmbeddingModelConfig
import org.llm4s.llmconnect.model.{ EmbeddingRequest, InputPurpose }
import org.llm4s.types.ProviderModelTypes.ModelName

val model = EmbeddingModelConfig(ModelName("text-embedding-3-small"), 1536)

for {
  cache <- InMemoryEmbeddingCache.create()
  queries = CachedEmbeddingClient(base, cache)
  _ <- queries.embed(EmbeddingRequest(Seq("what is llm4s?"), model, InputPurpose.Query)) // a miss
  _ <- queries.embed(EmbeddingRequest(Seq("what is llm4s?"), model, InputPurpose.Query)) // a hit
  _ <- queries.embed(EmbeddingRequest(Seq("what is llm4s?"), model))                     // a miss: a document
} yield queries.cacheStats
```

The wrapper:

- looks every input text up first, and sends only the texts it does not have to the base client, in **one** batched request, then returns the vectors in the original input order;
- sends a text that is repeated inside one request once;
- never caches a failure: an error from the base client is returned as it is, and the next call tries again;
- keeps the base client's response (its `usage`, `metadata` and `dim`) with the cached vectors merged in, so `usage` counts only the texts that were sent. A request answered wholly from the cache has no `usage`;
- is an `EmbeddingProvider`, like `EmbeddingClient` itself. Where an `EmbeddingClient` is required, wrap it in one:

```scala
import org.llm4s.llmconnect.EmbeddingClient
import org.llm4s.llmconnect.caching.{ CachedEmbeddingClient, InMemoryEmbeddingCache }

// A CachedEmbeddingClient is an EmbeddingProvider; wrap it where an EmbeddingClient is required.
InMemoryEmbeddingCache.create().map(cache => EmbeddingClient(CachedEmbeddingClient(base, cache)))
```

`cacheStats` returns `Some(CacheStats(size, hits, misses))` for a backend that keeps statistics (`InMemoryEmbeddingCache` does), and `None` for one that does not; `totalRequests` and `hitRatePercent` are computed from `hits` and `misses`. Every looked-up text counts, so the two calls above give 3 misses and 1 hit (25%), and a text repeated inside one request counts once per occurrence. `clearCache()` calls the backend's `clear()` and returns its `Result`: `InMemoryEmbeddingCache` empties itself and resets its statistics.

### The in-memory cache

`InMemoryEmbeddingCache.create(maxSize = 10000, ttl = None, clock = Clock.systemUTC())`, which refuses a `maxSize` or a `ttl` that is not positive:

- **Size.** At more than `maxSize` entries the least recently used one is evicted. Reading an entry counts as using it.
- **TTL.** With `ttl = Some(d)` an entry is expired once it is *older* than `d`. An entry exactly `d` old is still valid. Expiry is lazy: an expired entry is removed when it is read, and that read counts as a miss.
- **Threads.** It is safe to share between threads.
- **Time.** The TTL is measured with the `java.time.Clock` you pass; tests pass a fixed, movable one.

### What the key contains

The key function is given two things: one input text and the `EmbeddingRequest` it came in, which carries the model (`request.model.name`) and the `InputPurpose` (`request.purpose`). Some providers (Voyage, Jina and Cohere among them) embed a query and a document with the same text differently, so the purpose has to be part of the key.

The default, `CacheKeyGenerator.embeddingKey`, is the SHA-256 of the text, the model name and the purpose as 64 hex characters. Each part is prefixed with its length before hashing, so the encoding is unambiguous: no text or model name, whatever characters it contains, can produce another request's key. The text `a:b` with model `c` and the text `a` with model `b:c` have different keys, and so do a query for model `m` and a document for a model named `m#query`.

The key holds the model *name* only. It does not include the embedding dimension or the provider, so one cache shared by clients that use the same model name for different things would mix their vectors. If that matters to you, or you want to keep tenants apart in one cache, pass your own key function as the third argument. `CacheKeyGenerator.sha256` takes any number of parts and encodes them the same unambiguous way, so a tenant can simply be one more part:

```scala
import org.llm4s.llmconnect.caching.{ CacheKeyGenerator, CachedEmbeddingClient, InMemoryEmbeddingCache }
import org.llm4s.llmconnect.config.EmbeddingModelConfig
import org.llm4s.llmconnect.model.EmbeddingRequest
import org.llm4s.types.ProviderModelTypes.ModelName

// The tenant is one more part of the key; sha256 keeps every part apart from the others.
def tenantKey(tenant: String)(text: String, request: EmbeddingRequest): String =
  CacheKeyGenerator.sha256(tenant, request.model.name.asString, request.purpose.toString, text)

val cached =
  InMemoryEmbeddingCache.create().map(cache => CachedEmbeddingClient(base, cache, tenantKey("tenant-a")))

cached.flatMap(
  _.embed(EmbeddingRequest(Seq("hello"), EmbeddingModelConfig(ModelName("text-embedding-3-small"), 1536)))
)
```

### Your own storage

`EmbeddingCache` is a small trait: `get`, `put` and `clear`, each returning a `Result` so that a backend that can fail (Redis, a database) says so instead of throwing, and an optional `stats`. Implement it to keep vectors somewhere else. Expiry and eviction are then your backend's job. `CachedEmbeddingClient` logs a failed `get` and treats it as a miss, and logs a failed `put` and leaves the text uncached: the base client still answers.

```scala
import org.llm4s.llmconnect.caching.{ CacheStats, EmbeddingCache }
import org.llm4s.types.Result
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** A backend of your own: any store that can get and put a vector by key. */
class MapEmbeddingCache extends EmbeddingCache {
  private val store  = new ConcurrentHashMap[String, Seq[Double]]()
  private val hits   = new AtomicLong(0)
  private val misses = new AtomicLong(0)

  def get(key: String): Result[Option[Seq[Double]]] = {
    val found = Option(store.get(key))
    if (found.isDefined) hits.incrementAndGet() else misses.incrementAndGet()
    Right(found)
  }
  def put(key: String, embedding: Seq[Double]): Result[Unit] = { store.put(key, embedding); Right(()) }
  def clear(): Result[Unit]                                  = { store.clear(); Right(()) }
  override def stats(): Option[CacheStats] = Some(CacheStats(store.size(), hits.get(), misses.get()))
}
```

### Limits

- **No request coalescing.** The cache is checked and then filled in separate steps. If several threads miss the same text at the same moment, each one calls the base client; the last write wins. Four concurrent requests for the same new text made four provider calls.

## 4. Caching model responses

### `CacheConfig`

Build a `CacheConfig` with `CacheConfig.create`. It returns a `Result`, because the values are checked:

```scala
import org.llm4s.llmconnect.caching.CacheConfig
import scala.concurrent.duration._

CacheConfig.create(
  similarityThreshold = 0.95, // cosine similarity, 0.0 to 1.0
  ttl = 5.minutes,            // an older entry is ignored
  maxSize = 100               // least recently used entry is evicted beyond this
)
```

| Field | Type | Meaning |
|---|---|---|
| `similarityThreshold` | `Double`, 0.0 to 1.0 inclusive (`NaN` is rejected) | the minimum cosine similarity between the new prompt's embedding and a stored one for a hit |
| `ttl` | `FiniteDuration`, positive | an entry older than this is ignored |
| `maxSize` | `Int`, positive, default `1000` | the number of entries kept; beyond it the least recently used is evicted |

`create` reports every violated constraint at once, in the message of the `ValidationError` it returns. There is no public constructor: `CacheConfig(...)` without `create` does not compile. To change one field, use `withSimilarityThreshold`, `withTtl` or `withMaxSize`, which check the new value and return a `Result` too.

### The caching client

`CachingLLMClient` takes the client to wrap, an `EmbeddingClient` and the embedding model it should use, the `CacheConfig`, and a `Tracing`. This is the shape the [`SemanticCachingSample`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/cache/SemanticCachingSample.scala) uses:

```scala
import org.llm4s.llmconnect.caching.CachingLLMClient
import org.llm4s.llmconnect.config.EmbeddingModelConfig
import org.llm4s.types.ProviderModelTypes.ModelName

CachingLLMClient(
  baseClient = baseClient,
  embeddingClient = embeddingClient,
  embeddingModel = EmbeddingModelConfig(ModelName("text-embedding-3-small"), 1536),
  config = cacheConfig,
  tracing = tracing
)
```

It is an `LLMClient`, so it goes anywhere the client you wrap would go. The sample shows it end to end against a real provider: it needs an OpenAI key (see [running the samples](../getting-started/configuration#running-the-samples)), then

```
sbt "samples/runMain org.llm4s.samples.cache.SemanticCachingSample"
```

### How a lookup works

On each `complete(conversation, options)`:

1. The cache builds a prompt from the **user and system messages** only, as lines of `role: content`, and embeds it with your `EmbeddingClient`. That is one embedding call, and the prompt text goes to your embedding provider.
2. It compares that embedding with every stored one by cosine similarity. A stored entry is a candidate when its similarity is **at or above** `similarityThreshold`.
3. A candidate is a hit when its `CompletionOptions` **match** the request's on every field that changes the answer (temperature, tools, `reasoning`, `thinking` and the rest; every field but `promptCache`) and it is **within the TTL**. If several qualify, the most similar wins. The fields are listed explicitly, so `promptCache`, provider-side prompt caching ([Cost controls](cost-controls#provider-side-prompt-caching)), is left out of the match instead of splitting one cached answer into two.
4. On a hit the stored `Completion` is returned and the entry counts as recently used. It is the same object each time, so do not mutate it.
5. On a miss the base client is called, a successful result is stored, and it is returned.

### What is, and is not, compared

Only user and system messages are embedded, so the cache answers **first turns**: a conversation of system and user messages only.

A conversation with an **assistant or tool message bypasses the cache**: it is neither looked up nor stored, and its text never reaches the embedding provider. Otherwise two conversations that differ only in what the model said earlier (`pick a number` / `7` / `double it` and the same with `3`) would share one answer, and every step of a tool loop, whose user and system text does not change, would be served the first step's tool-call completion. The later turns of a multi-turn conversation therefore always reach the model. A conversation with an image or a document bypasses it too, since the prompt is embedded as text.

### Choosing the threshold

A high threshold gives few false hits and few hits; a low one the opposite. The right value depends on the embedding model and on your questions, so measure it on real queries. The sample uses `0.95`.

Do not use `1.0` to mean "exact match". Similarity is computed in floating point, and even an identical prompt can come out a hair below `1.0`: with an embedding of `(0.3, 0.3, 0.3)` the same prompt asked twice was a miss at a threshold of `1.0`. If you want exact matching, use the exact embedding cache above, or a threshold just under `1.0`.

### TTL, size and memory

- An entry older than `ttl` is skipped (one exactly `ttl` old is still used, as in the embedding cache), but it is **not removed**. It stays in memory until the least-recently-used rule evicts it, so `maxSize`, not `ttl`, is what bounds memory.
- The lookup compares the new embedding with every stored entry, so its cost grows with `maxSize`. Keep it modest.
- Use `withClock` to control time in tests. The clock is only consulted for the TTL, and `withClock` returns a new client with an empty cache, so call it where the client is built:

```scala
import org.llm4s.llmconnect.caching.CachingLLMClient
import org.llm4s.llmconnect.config.EmbeddingModelConfig
import org.llm4s.types.ProviderModelTypes.ModelName

// The clock only decides whether an entry is still within its TTL. Tests pass a fixed, movable one.
CachingLLMClient(
  baseClient,
  embeddingClient,
  EmbeddingModelConfig(ModelName("text-embedding-3-small"), 1536),
  cacheConfig,
  tracing
).withClock(clock)
```

### What is never cached

- **Streaming.** `streamComplete` goes straight to the base client and neither reads nor fills the cache.
- **Tool turns and media.** A conversation with a tool call, a tool result, an image or a document goes straight to the base client.
- **Failures.** If the base client returns an error, the error is returned and nothing is stored.
- **When the embedding call fails.** If embedding the prompt fails or returns nothing, the request goes to the base client uncached. The only trace of it is a warning in the log: no trace event is emitted, so a cache whose embedding service is down looks like a cache that always misses.

### Sharing, privacy and threads

- The entries belong to that `CachingLLMClient` instance. Everyone who uses the instance shares them; nothing is keyed by user or tenant. Do not share one instance between users whose answers must not mix, and give each its own.
- The entries live in memory, and a restart empties the cache.
- It is safe to call from several threads. The model calls themselves are not serialised, and like the embedding cache it does not coalesce: several threads asking the same new question at once all call the model (four concurrent identical requests made four model calls).
- The completion cache has no way to inspect or clear it. To start again, create a new instance.

## 5. Seeing what the cache did

The completion cache reports each decision to the `Tracing` you give it. A hit sends `TraceEvent.CacheHit(similarity, threshold, timestamp)`; a miss sends `TraceEvent.CacheMiss(reason, timestamp)`, where the reason says why:

| `reason` | `reason.value` | Meaning |
|---|---|---|
| `LowSimilarity` | `low_similarity` | no stored entry reached the threshold (this includes an empty cache) |
| `TtlExpired` | `ttl_expired` | entries reached the threshold, and some had the same options, but none was within the TTL |
| `OptionsMismatch` | `options_mismatch` | entries reached the threshold, but none had the same `CompletionOptions` |

A `Tracing` that records them, and a way to print one:

```scala
import org.llm4s.trace.{ TraceEvent, Tracing }
import org.llm4s.types.Result
import scala.collection.mutable.ListBuffer

def collectingTracing(): (Tracing, () => List[TraceEvent]) = {
  val events = ListBuffer.empty[TraceEvent]
  val tracing = new Tracing {
    override def traceEvent(event: TraceEvent): Result[Unit] = { events.synchronized(events += event); Right(()) }
  }
  (tracing, () => events.synchronized(events.toList))
}

def describe(event: TraceEvent): String = event match {
  case TraceEvent.CacheHit(similarity, threshold, _) => f"hit, similarity $similarity%.3f >= $threshold%.3f"
  case TraceEvent.CacheMiss(reason, _)               => s"miss: ${reason.value}"
  case other                                         => other.eventType
}
```

Asking the same question twice then gives `miss: low_similarity` followed by `hit, similarity 1.000 >= 0.900` (for a threshold of `0.900`). The bundled tracing backends already handle both events: `ConsoleTracing` prints `CACHE HIT` (with the similarity and threshold) and `CACHE MISS` (with the reason), the Langfuse backend records a `Cache Hit` or `Cache Miss` span with the same values, and the OpenTelemetry backend records a `Cache Hit` or `Cache Miss` event with `similarity`, `threshold` and `reason` attributes.

The embedding cache has no trace events; read its `cacheStats` instead (section 3).

## 6. Where caching does not belong

- Calls that should return a fresh, varied or personalised answer.
- Calls with side effects, such as the steps of an agent that runs tools.
- Anything where a wrong answer from a near-miss prompt costs more than the model call saved.
- Several users on one `CachingLLMClient`, when their answers must stay separate.

## See also

- [Error Handling](error-handling): the `Result` and `LLMError` types every call here returns.
- [Vector Store](vector-store): where the vectors of an indexed corpus live, which a cache does not replace.
- [`SemanticCachingSample`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/cache/SemanticCachingSample.scala): the cache against a real provider.
