package org.llm4s.vectorstore.redis

import org.llm4s.error.{ AuthenticationError, ConfigurationError, NetworkError, ProcessingError, ValidationError }
import org.llm4s.vectorstore.{ KeywordDocument, MetadataFilter }
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class RedisKeywordIndexSpec extends AnyFlatSpec with Matchers with EitherValues {

  import FakeRedis.*
  import RedisKeywordIndex.*
  import RedisQueries.{ entryTag, keyTag }

  private val config = RedisConfig(index = "kw")

  private def fresh(): (FakeRedis, RedisKeywordIndex) = {
    val fake = new FakeRedis
    (fake, RedisKeywordIndex(config, fake).value)
  }

  /** An `FT.INFO` reply for a keyword index. */
  private val keywordInfo: RedisReply =
    RedisReply.Arr(
      Seq(
        RedisReply.str("index_name"),
        RedisReply.str("kw"),
        RedisReply.str("attributes"),
        RedisReply.Arr(
          Seq(
            RedisReply.Arr(Seq("identifier", "terms", "type", "TEXT").map(RedisReply.str)),
            RedisReply.Arr(Seq("identifier", "grams", "type", "TEXT").map(RedisReply.str))
          )
        )
      )
    )

  /** A fake whose keyword index exists. */
  private def withIndex(): (FakeRedis, RedisKeywordIndex) = {
    val (fake, index) = fresh()
    fake.respond { case Seq("FT.INFO", _*) => keywordInfo }
    (fake, index)
  }

  /** A `WITHSCORES` search reply over `(key, score, fields)`. */
  private def scoredReply(docs: (String, Double, Seq[(String, RedisReply)])*): RedisReply =
    RedisReply.Arr(
      RedisReply.Integer(docs.size.toLong) +: docs.flatMap { case (k, score, fs) =>
        Seq(RedisReply.str(k), RedisReply.str(score.toString), fields(fs*))
      }
    )

  private def docFields(id: String, content: String, metadata: Map[String, String] = Map.empty) =
    Seq(
      "id"       -> RedisReply.str(id),
      "content"  -> RedisReply.str(content),
      "metadata" -> RedisReply.str(RedisQueries.metadataJson(metadata))
    )

  private def processingMessage(result: Either[org.llm4s.error.LLMError, ?]): String =
    result.left.value match {
      case e: ProcessingError => e.message
      case other              => fail(s"expected a ProcessingError, got $other")
    }

  // ============================================================
  // Construction
  // ============================================================

  "RedisKeywordIndex" should "refuse an invalid config" in {
    RedisKeywordIndex(RedisConfig(port = 0), new FakeRedis).left.value shouldBe a[ConfigurationError]
    RedisKeywordIndex(RedisConfig(port = 0)).left.value shouldBe a[ConfigurationError]
  }

  it should "build an index with a client of its own without connecting, and close it" in {
    val index = RedisKeywordIndex.local().value
    index.config.index shouldBe DefaultIndex
    index.config.effectivePrefix shouldBe s"$DefaultIndex:"
    index.close()
  }

  it should "leave a connection passed in open on close" in {
    val (fake, index) = fresh()
    index.close()
    fake.closed shouldBe false
  }

  // ============================================================
  // Writes
  // ============================================================

  "index" should "create a keyword index on the first write, then write the document's hash" in {
    val (fake, index) = fresh()
    index.index(KeywordDocument("d1", "A “state-of-the-art” compiler, 日本語", Map("lang" -> "en"))).value
    fake.named("FT.CREATE").loneElement shouldBe
      Seq("FT.CREATE", "kw", "ON", "HASH", "PREFIX", "1", "llm4s-keyword-index:kw:", "STOPWORDS", "0", "SCHEMA") ++
      Seq("terms", "TEXT", "grams", "TEXT", "NOSTEM") ++
      Seq("meta_tags", "TAG", "SEPARATOR", ",", "CASESENSITIVE", "meta_keys", "TAG", "SEPARATOR", ",", "CASESENSITIVE")
    fake.named("DEL") shouldBe empty // one HSET replaces the whole document (#4437)
    val hash = fake.named("HSET").loneElement
    hash.take(2) shouldBe Seq("HSET", "llm4s-keyword-index:kw:d1")
    hash.drop(2).grouped(2).map(p => p(0) -> p(1)).toMap shouldBe Map(
      "id"        -> "d1",
      "content"   -> "A “state-of-the-art” compiler, 日本語",
      "metadata"  -> """{"lang":"en"}""",
      "terms"     -> "A state of the art compiler",
      "grams"     -> "日本 本語",
      "meta_tags" -> entryTag("lang", "en"),
      "meta_keys" -> keyTag("lang")
    )
  }

  it should "not create an index that already exists, and accept one another writer created meanwhile" in {
    val (fake, index) = withIndex()
    index.index(KeywordDocument("d1", "x")).value
    fake.named("FT.CREATE") shouldBe empty

    val (racing, raced) = fresh()
    racing.enqueue("FT.CREATE", RedisReply.Error("Index already exists"))
    raced.index(KeywordDocument("d1", "x")).value
    racing.named("HSET") should have size 1
  }

  it should "ask whether the index exists on every write, so a dropped index is created again" in {
    val (fake, index) = fresh()
    index.index(KeywordDocument("d1", "x")).value
    index.index(KeywordDocument("d2", "y")).value
    fake.named("FT.INFO") should have size 2
    fake.named("FT.CREATE") should have size 2
  }

  it should "refuse an index that is not a keyword index, writing nothing" in {
    val (fake, index) = fresh()
    fake.respond { case Seq("FT.INFO", _*) => FakeRedis.info(3) }
    index.index(KeywordDocument("d1", "x")).left.value match {
      case e: ConfigurationError => e.message should include("not a keyword index")
      case other                 => fail(s"expected a ConfigurationError, got $other")
    }
    fake.named("HSET") shouldBe empty
  }

  it should "fail with the server's message when the index cannot be read or created" in {
    val (fake, index) = fresh()
    fake.enqueue("FT.INFO", RedisReply.Error("ERR something"))
    processingMessage(index.index(KeywordDocument("d1", "x"))) should include("ERR something")

    fake.enqueue("FT.CREATE", RedisReply.Error("ERR bad schema"))
    processingMessage(index.index(KeywordDocument("d1", "x"))) should include("ERR bad schema")
    fake.named("HSET") shouldBe empty
  }

  "indexBatch" should "write nothing for no documents, and pipelines of at most WriteBatch documents" in {
    val (fake, index) = withIndex()
    index.indexBatch(Seq.empty).value
    fake.commands shouldBe empty

    index.indexBatch((1 to WriteBatch + 1).map(i => KeywordDocument(s"d$i", "words"))).value
    fake.pipelines shouldBe 2
    fake.named("HSET") should have size (WriteBatch + 1).toLong
  }

  it should "fail with the first error reply of a pipeline, and send no later batch" in {
    val (fake, index) = withIndex()
    fake.enqueue("HSET", RedisReply.Error("OOM command not allowed"))
    processingMessage(index.indexBatch((1 to WriteBatch + 1).map(i => KeywordDocument(s"d$i", "w")))) should
      include("OOM")
    fake.pipelines shouldBe 1
  }

  it should "report refused credentials as an AuthenticationError" in {
    val (fake, index) = fresh()
    fake.enqueue("FT.INFO", RedisReply.Error("NOAUTH Authentication required."))
    index.indexBatch(Seq(KeywordDocument("d", "x"))).left.value shouldBe an[AuthenticationError]
  }

  "delete and deleteBatch" should "delete the documents' keys, and send nothing for no ids" in {
    val (fake, index) = fresh()
    index.delete("a").value
    index.deleteBatch(Seq("b", "c")).value
    index.deleteBatch(Seq.empty).value
    fake.named("DEL") shouldBe Seq(
      Seq("DEL", "llm4s-keyword-index:kw:a"),
      Seq("DEL", "llm4s-keyword-index:kw:b", "llm4s-keyword-index:kw:c")
    )
  }

  "deleteByPrefix" should "delete the keys with that literal prefix and say how many" in {
    val (fake, index) = fresh()
    fake.enqueue(
      "SCAN",
      scan("7", "llm4s-keyword-index:kw:a*1", "llm4s-keyword-index:kw:a*2"),
      scan("0", "llm4s-keyword-index:kw:a*3")
    )
    fake.enqueue("DEL", RedisReply.Integer(2), RedisReply.Integer(1))
    index.deleteByPrefix("a*").value shouldBe 3L
    fake.named("SCAN").map(_(3)) shouldBe Seq("llm4s-keyword-index:kw:a\\**", "llm4s-keyword-index:kw:a\\**")
  }

  it should "fail on an unexpected reply" in {
    val (fake, index) = fresh()
    fake.enqueue("SCAN", RedisReply.str("not a scan"))
    processingMessage(index.deleteByPrefix("a")) should include("unexpected reply")
    fake.enqueue("SCAN", scan("0", "llm4s-keyword-index:kw:a"))
    fake.enqueue("DEL", RedisReply.str("OK"))
    processingMessage(index.deleteByPrefix("a")) should include("unexpected reply")
  }

  "delete, deleteBatch, deleteByPrefix and clear" should "refuse an index that is not a keyword index, deleting nothing" in {
    val (fake, index) = fresh()
    fake.respond { case Seq("FT.INFO", _*) => FakeRedis.info(3) }
    Seq(index.delete("d1"), index.deleteBatch(Seq("d1", "d2")), index.deleteByPrefix("d"), index.clear()).foreach {
      result => result.left.value shouldBe a[ConfigurationError]
    }
    fake.names.distinct shouldBe Seq("FT.INFO")
  }

  it should "fail with the server's message when the index cannot be read" in {
    val (fake, index) = fresh()
    fake.enqueue("FT.INFO", RedisReply.Error("ERR something"))
    processingMessage(index.delete("d1")) should include("ERR something")
    fake.named("DEL") shouldBe empty
  }

  "Keys" should "stay apart from a vector store's, even with the same keyPrefix" in {
    val fake   = new FakeRedis
    val shared = RedisConfig(index = "kw").withKeyPrefix("app:")
    val index  = RedisKeywordIndex(shared, fake).value
    index.index(KeywordDocument("d1", "x")).value
    fake.named("HSET").loneElement(1) shouldBe "llm4s-keyword-index:app:d1"
    fake.named("FT.CREATE").loneElement.slice(3, 7) shouldBe Seq("HASH", "PREFIX", "1", "llm4s-keyword-index:app:")
    // a vector store over the same config writes app:d1, which no keyword index's key or prefix covers
    RedisVectorStore(shared.withIndex("v"), new FakeRedis).value.config.effectivePrefix shouldBe "app:"
    (keyPrefix(shared) should not).startWith("app:")
  }

  "clear" should "drop the index and delete every document, the index missing or not" in {
    val (fake, index) = fresh()
    fake.enqueue("FT.DROPINDEX", RedisReply.Error("Unknown index name"))
    fake.enqueue("SCAN", scan("0", "llm4s-keyword-index:kw:a"))
    index.clear().value
    fake.names shouldBe Seq("FT.INFO", "FT.DROPINDEX", "SCAN", "DEL")
    fake.named("SCAN").loneElement(3) shouldBe "llm4s-keyword-index:kw:*"
  }

  it should "fail when the server refuses to drop the index" in {
    val (fake, index) = fresh()
    fake.enqueue("FT.DROPINDEX", RedisReply.Error("ERR busy"))
    processingMessage(index.clear()) should include("ERR busy")
    fake.named("SCAN") shouldBe empty
  }

  // ============================================================
  // Reads
  // ============================================================

  "search" should "send the words as a BM25 query and read the scored documents, best first" in {
    val (fake, index) = withIndex()
    fake.enqueue(
      "FT.SEARCH",
      scoredReply(
        ("llm4s-keyword-index:kw:b", 2.5, docFields("b", "beta", Map("k" -> "v"))),
        ("llm4s-keyword-index:kw:a", 1.0, docFields("a", "alpha"))
      )
    )
    val results = index.search("alpha \"beta\"", 5).value
    results.map(r => (r.id, r.content, r.score, r.metadata, r.highlights)) shouldBe Seq(
      ("b", "beta", 2.5, Map("k" -> "v"), Seq.empty),
      ("a", "alpha", 1.0, Map.empty, Seq.empty)
    )
    fake.named("FT.SEARCH").loneElement shouldBe
      Seq("FT.SEARCH", "kw", "@terms:(alpha | beta)", "WITHSCORES", "SCORER", "BM25STD") ++
      Seq("RETURN", "3", "id", "content", "metadata", "LIMIT", "0", "5", "DIALECT", "2")
  }

  it should "add the filter to the query, and answer a filter that matches nothing without asking" in {
    val (fake, index) = withIndex()
    fake.enqueue("FT.SEARCH", scoredReply())
    index.search("alpha", 5, Some(MetadataFilter.Equals("lang", "en"))).value shouldBe empty
    fake.named("FT.SEARCH").loneElement(2) shouldBe s"(@terms:(alpha)) (@meta_tags:{${entryTag("lang", "en")}})"

    fake.reset()
    index.search("alpha", 5, Some(MetadataFilter.In("lang", Set.empty))).value shouldBe empty
    fake.commands shouldBe empty
  }

  it should "answer a blank query, one of punctuation only and a topK of 0 without asking" in {
    val (fake, index) = withIndex()
    index.search("", 5).value shouldBe empty
    index.search(" \"* ", 5).value shouldBe empty
    index.search("alpha", 0).value shouldBe empty
    fake.commands shouldBe empty
  }

  it should "refuse a filter that compares numbers or times" in {
    val (fake, index) = withIndex()
    index.search("alpha", 5, Some(MetadataFilter.Gt("rank", 1))).left.value shouldBe a[ValidationError]
    fake.commands shouldBe empty
  }

  it should "answer an index that does not exist yet with nothing" in {
    val (_, index) = fresh()
    index.search("alpha", 5).value shouldBe empty
  }

  it should "fall back to BM25 on a server without BM25STD" in {
    val (fake, index) = withIndex()
    fake.enqueue(
      "FT.SEARCH",
      RedisReply.Error("Could not find the given scorer"),
      scoredReply(("llm4s-keyword-index:kw:a", 1.0, docFields("a", "alpha")))
    )
    index.search("alpha", 5).value.map(_.id) shouldBe Seq("a")
    fake.named("FT.SEARCH").map(_(5)) shouldBe Seq("BM25STD", "BM25")
  }

  it should "fail with the server's message on any other error, and on an unexpected reply" in {
    val (fake, index) = withIndex()
    fake.enqueue("FT.SEARCH", RedisReply.Error("Syntax error at offset 3"))
    processingMessage(index.search("alpha", 5)) should include("Syntax error")
    fake.enqueue("FT.SEARCH", RedisReply.Error("Could not find the given scorer"), RedisReply.Error("ERR down"))
    processingMessage(index.search("alpha", 5)) should include("ERR down")
    fake.enqueue("FT.SEARCH", RedisReply.str("nonsense"))
    processingMessage(index.search("alpha", 5)) should include("unexpected reply")
  }

  it should "pass a transport failure through" in {
    val (fake, index) = withIndex()
    fake.enqueueResult("FT.SEARCH", Left(NetworkError("connection refused", None, "redis://localhost:6379")))
    index.search("alpha", 5).left.value shouldBe a[NetworkError]
  }

  "searchWithHighlights" should "ask for one summarised fragment of the indexed words, and return it" in {
    val (fake, index) = withIndex()
    fake.enqueue(
      "FT.SEARCH",
      scoredReply(
        (
          "llm4s-keyword-index:kw:a",
          2.0,
          docFields("a", "the compiler.") :+ ("terms" -> RedisReply.str("the <b>compiler</b>"))
        ),
        ("llm4s-keyword-index:kw:b", 1.0, docFields("b", "日本語") :+ ("terms" -> RedisReply.str("")))
      )
    )
    val results = index.searchWithHighlights("compiler", 5, snippetLength = 120).value
    results.map(r => (r.id, r.content, r.highlights)) shouldBe Seq(
      ("a", "the compiler.", Seq("the <b>compiler</b>")),
      ("b", "日本語", Seq.empty)
    )
    val sent = fake.named("FT.SEARCH").loneElement
    sent.slice(6, 12) shouldBe Seq("RETURN", "4", "id", "content", "metadata", "terms")
    sent.containsSlice(Seq("HIGHLIGHT", "FIELDS", "1", "terms", "TAGS", "<b>", "</b>")) shouldBe true
    sent.containsSlice(Seq("SUMMARIZE", "FIELDS", "1", "terms", "FRAGS", "1", "LEN", "20")) shouldBe true
  }

  it should "ask for at least a few words however short the snippet" in {
    val (fake, index) = withIndex()
    fake.enqueue("FT.SEARCH", scoredReply())
    index.searchWithHighlights("compiler", 5, snippetLength = 1).value shouldBe empty
    fake.named("FT.SEARCH").loneElement.containsSlice(Seq("LEN", MinSnippetWords.toString)) shouldBe true
  }

  "get" should "read a document back, and None for one that does not exist" in {
    val (fake, index) = fresh()
    fake.enqueue("HGETALL", fields(docFields("a", "alpha", Map("k" -> "v"))*))
    index.get("a").value shouldBe Some(KeywordDocument("a", "alpha", Map("k" -> "v")))
    index.get("missing").value shouldBe None
    fake.named("HGETALL").map(_(1)) shouldBe Seq("llm4s-keyword-index:kw:a", "llm4s-keyword-index:kw:missing")
  }

  it should "read a hash missing its fields as an empty document under its key's id" in {
    val (fake, index) = fresh()
    fake.enqueue("HGETALL", fields("terms" -> RedisReply.str("x")))
    index.get("a").value shouldBe Some(KeywordDocument("a", ""))
  }

  "count and stats" should "count the index's documents, 0 when it does not exist" in {
    val (fake, index) = fresh()
    index.count().value shouldBe 0L
    fake.enqueue("FT.SEARCH", RedisReply.Arr(Seq(RedisReply.Integer(4))), RedisReply.Arr(Seq(RedisReply.Integer(4))))
    index.count().value shouldBe 4L
    // no server time limit: past it the server would answer with what it counted so far (#4444)
    fake.named("FT.SEARCH").last.containsSlice(Seq("TIMEOUT", "0")) shouldBe true
    index.stats().value.totalDocuments shouldBe 4L
    fake.enqueue("FT.SEARCH", RedisReply.Error("ERR down"))
    processingMessage(index.count()) should include("ERR down")
  }

  "isKeywordIndex" should "tell a keyword index's FT.INFO from a vector store's" in {
    isKeywordIndex(keywordInfo) shouldBe true
    isKeywordIndex(FakeRedis.info(3)) shouldBe false
    isKeywordIndex(RedisReply.Arr(Seq.empty)) shouldBe false
  }

  "scoredDocuments" should "refuse a reply that is not a search reply" in {
    an[IllegalStateException] should be thrownBy scoredDocuments(RedisReply.str("x"))
  }

  extension [A](as: Seq[A])
    private def loneElement: A = {
      as should have size 1
      as.head
    }
}
