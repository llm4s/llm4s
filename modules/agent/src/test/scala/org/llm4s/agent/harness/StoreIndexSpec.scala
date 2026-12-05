package org.llm4s.agent.harness

import org.llm4s.agent.encryption.{ EncryptingLongTermStore, EncryptionKey, KeyId, StaticKeySource }
import org.llm4s.agent.graph.{ FencingToken, RunContext, ThreadId }
import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.config.EmbeddingModelConfig
import org.llm4s.llmconnect.model.{ EmbeddingRequest, EmbeddingResponse, InputPurpose }
import org.llm4s.llmconnect.provider.EmbeddingProvider
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Clock
import java.util.UUID

/**
 * [[StoreIndex]] and the in-memory store's [[LongTermStore.semanticSearch]] (#2771): which text is embedded, when a
 * kept vector is used, batching, and what a search keeps. The ranking every store shares is `LongTermStoreContract`'s.
 */
class StoreIndexSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val ns = Namespace(None, Vector("notes"))

  /** One dimension per letter `a` to `d`, counting it; every request recorded, documents and queries apart. */
  private class Letters extends EmbeddingProvider {
    @volatile var requests: Vector[(InputPurpose, Int)] = Vector.empty
    @volatile var during: () => Unit                    = () => ()
    def model: EmbeddingModelConfig                     = EmbeddingModelConfig(ModelName("letters"), 4)
    def embed(request: EmbeddingRequest): Result[EmbeddingResponse] = {
      requests = requests :+ (request.purpose -> request.input.size)
      if (request.purpose == InputPurpose.Document) during()
      Right(EmbeddingResponse(request.input.map(t => "abcd".map(c => t.count(_ == c).toDouble))))
    }
    def documents: Int = requests.collect { case (InputPurpose.Document, n) => n }.sum
  }

  private def put(store: LongTermStore, key: String, value: ujson.Value): Unit =
    store
      .modify[Unit](
        ns,
        key,
        RunContext.outsideRuntime(ThreadId(s"idx-${UUID.randomUUID()}")).effectKey("spec", UUID.randomUUID().toString),
        FencingToken(0)
      )(_ => Right(StoreChange.Put(value, ())))
      .value

  private def entry(key: String, value: ujson.Value): StoreEntry =
    StoreEntry(key, StoreItem(value, java.time.Instant.EPOCH))

  "A StoreIndex" should "embed every string of a value in document order, or only its fields, in their order" in {
    val letters = new Letters
    val value   = ujson.Obj("title" -> "t", "body" -> ujson.Arr("b1", ujson.Obj("x" -> "b2", "n" -> 3)), "tag" -> "g")
    StoreIndex(letters, letters.model).text(value) shouldBe Some("t\nb1\nb2\ng")
    StoreIndex(letters, letters.model, Vector("tag", "body")).text(value) shouldBe Some("g\nb1\nb2")
    StoreIndex(letters, letters.model, Vector("missing")).text(value) shouldBe None
    StoreIndex(letters, letters.model, Vector("tag")).text(ujson.Str("g")) shouldBe None
    StoreIndex(letters, letters.model).text(ujson.Arr(1, true, ujson.Null)) shouldBe None
    StoreIndex(letters, letters.model).text(ujson.Arr("", "")) shouldBe None
    StoreIndex(letters, letters.model).withFields(Vector("tag")).fields shouldBe Vector("tag")
    an[IllegalArgumentException] should be thrownBy StoreIndex(letters, EmbeddingModelConfig(ModelName("m"), 0))
  }

  it should "keep a vector with a digest no two texts share, and a model of name and dimensions" in {
    val letters = new Letters
    StoreIndex.digest("a\uD800") should not be StoreIndex.digest("a?")
    StoreIndex.digest("a") shouldBe StoreIndex.digest("a")
    StoreIndex(letters, letters.model).modelId shouldBe "letters/4"
    StoreIndex(letters, letters.model.withDimensions(8)).modelId shouldBe "letters/8"
  }

  it should "score by cosine, an all-zero vector at 0" in {
    StoreIndex.cosine(Array(1f, 0f), Array(2f, 0f)) shouldBe 1.0 +- 1e-9
    StoreIndex.cosine(Array(1f, 0f), Array(0f, 3f)) shouldBe 0.0
    StoreIndex.cosine(Array(0f, 0f), Array(1f, 1f)) shouldBe 0.0
  }

  "A semantic search" should "use a kept vector only when it embeds the same text with the same model" in {
    val letters = new Letters
    val index   = StoreIndex(letters, letters.model)
    val entries = Vector(entry("same", ujson.Str("a")), entry("edited", ujson.Str("b")), entry("model", ujson.Str("c")))
    val kept = Map(
      "same"   -> StoreIndex.Indexed(StoreIndex.digest("a"), index.modelId, Array(1f, 0f, 0f, 0f)),
      "edited" -> StoreIndex.Indexed(StoreIndex.digest("old"), index.modelId, Array(0f, 1f, 0f, 0f)),
      "model"  -> StoreIndex.Indexed(StoreIndex.digest("c"), "letters/3", Array(0f, 0f, 1f))
    )
    val found = StoreIndex.search(index, "a", entries, kept.get, 10).value
    found.fresh.map(_._1) shouldBe Vector("edited", "model")
    found.fresh.map(_._2.model).distinct shouldBe Vector("letters/4")
    letters.requests shouldBe Vector(InputPurpose.Query -> 1, InputPurpose.Document -> 2)
    found.listing.items.map(_.entry.key) shouldBe Vector("same", "edited", "model")
  }

  it should "embed what it must in batches" in {
    val letters = new Letters
    val entries = (1 to StoreIndex.Batch * 2 + 2).toVector.map(i => entry(f"k$i%04d", ujson.Str("a")))
    StoreIndex.search(StoreIndex(letters, letters.model), "a", entries, _ => None, 5).value.listing.truncated shouldBe
      true
    letters.requests.collect { case (InputPurpose.Document, n) => n } shouldBe
      Vector(StoreIndex.Batch, StoreIndex.Batch, 2)
  }

  "The in-memory store" should "keep no vector of an item written while its text was being embedded" in {
    val letters = new Letters
    val store   = InMemoryLongTermStore(StoreLimits.default, Clock.systemUTC(), StoreIndex(letters, letters.model))
    put(store, "x", ujson.Str("a"))
    put(store, "y", ujson.Str("b"))
    letters.during = () => {
      letters.during = () => ()
      put(store, "x", ujson.Str("c"))
    }
    store.semanticSearch(ns, "a", 10).value.items.map(_.entry.key) shouldBe Vector("x", "y")
    store.indexedItems shouldBe 1
    // the next search embeds x's new text, and only it
    letters.requests = Vector.empty
    store.semanticSearch(ns, "c", 10).value.items.map(_.entry.key) shouldBe Vector("x", "y")
    letters.documents shouldBe 1
    store.indexedItems shouldBe 2
  }

  it should "answer that it has no semantic search when opened without an index" in {
    InMemoryLongTermStore().semanticSearch(ns, "a", 10).left.value shouldBe a[ValidationError]
  }

  "An encrypting store" should "refuse a semantic search, even over an indexed store" in {
    val letters = new Letters
    val inner   = InMemoryLongTermStore(StoreIndex(letters, letters.model))
    val store   = EncryptingLongTermStore(inner, StaticKeySource(EncryptionKey.generate(KeyId("k1"))))
    put(inner, "plain", ujson.Str("a"))
    store.semanticSearch(ns, "a", 10).left.value.message should include("would reveal it")
    letters.requests shouldBe empty
  }
}
