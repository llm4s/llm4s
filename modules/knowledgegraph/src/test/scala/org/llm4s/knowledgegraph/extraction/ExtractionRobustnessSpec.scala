package org.llm4s.knowledgegraph.extraction

import org.llm4s.error.{ LLMError, ProcessingError, RateLimitError }
import org.llm4s.knowledgegraph.{ Graph, Node }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model._
import org.llm4s.types.ProviderModelTypes.{ ModelName, ProviderId }
import org.llm4s.types.Result
import org.scalatest.LoneElement
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import java.time.Instant
import scala.collection.mutable

/** Extraction survives imperfect replies, long documents and failing calls (#2978). */
class ExtractionRobustnessSpec extends AnyFunSuite with Matchers with LoneElement {

  /** Answers each call with `reply(conversation, callNumber)`, recording the conversations and options. */
  final private class Scripted(reply: (Conversation, Int) => Either[LLMError, (String, FinishReason)])
      extends LLMClient {
    val calls: mutable.ArrayBuffer[(Conversation, CompletionOptions)] = mutable.ArrayBuffer.empty

    override def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] =
      synchronized {
        calls += (conversation -> options)
        reply(conversation, calls.size).map { case (text, reason) =>
          Completion(
            id = "id",
            created = Instant.ofEpochSecond(1L),
            model = ModelName("m"),
            message = AssistantMessage(text = Some(text)),
            usage = None,
            finishReason = reason
          )
        }
      }

    override def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] = complete(conversation, options)

    override def contextWindow: Int     = 8192
    override def reserveCompletion: Int = 1024

    def userTexts: Seq[String] = calls.toSeq.map(_._1.messages.last.content)
  }

  private def replies(texts: String*): Scripted =
    new Scripted((_, n) => Right((texts.lift(n - 1).getOrElse(texts.last), FinishReason.Stop)))

  private val OneNode = """{"nodes": [{"id": "1", "label": "Person", "properties": {"name": "Alice"}}], "edges": []}"""

  // ─── one retry, finish reasons, JSON mode ────────────────────────────────────────────────

  test("a malformed reply is asked about once more, with the reason, and the second reply is used") {
    val llm = replies("Sorry, I cannot do JSON today.", OneNode)
    new FreeFormExtractor(llm).extract("Alice.").map(_.nodes.keySet) shouldBe Right(Set("1"))
    llm.calls should have size 2
    val retry = llm.calls(1)._1.messages
    retry.takeRight(2).head shouldBe AssistantMessage("Sorry, I cannot do JSON today.")
    retry.last.content should include("could not be read as a knowledge graph")
  }

  test("a reply that stays malformed fails after one retry") {
    val llm = replies("no graph here")
    new SchemaGuidedExtractor(llm).extract("Alice.", ExtractionSchema.simple(Seq("Person"), Nil)).isLeft shouldBe true
    llm.calls should have size 2
  }

  test("an empty reply is retried with the original conversation, without an empty assistant turn") {
    val llm = new Scripted((_, n) => Right((if (n == 1) "   " else OneNode, FinishReason.Stop)))
    new FreeFormExtractor(llm).extract("Alice.").map(_.nodes.keySet) shouldBe Right(Set("1"))
    llm.calls should have size 2
    val (first, second) = (llm.calls(0)._1.messages, llm.calls(1)._1.messages)
    second shouldBe first
    second.collect { case a: AssistantMessage => a } shouldBe empty
    second.map(_.content).exists(_.contains("could not be read as a knowledge graph")) shouldBe false
  }

  test("a retry cut at the output limit is refused as truncated, after exactly two calls") {
    val llm = new Scripted((_, n) =>
      if (n == 1) Right(("not json", FinishReason.Stop))
      else Right(("""{"nodes": [{"id": "1", "lab""", FinishReason.Length))
    )
    val error = new FreeFormExtractor(llm).extract("Alice.").left.toOption.get
    error.message should include("output limit")
    error shouldBe a[ProcessingError]
    error.asInstanceOf[ProcessingError].operation shouldBe "knowledge_graph_extraction"
    llm.calls should have size 2
    llm.calls(1)._1.messages.takeRight(2).head shouldBe AssistantMessage("not json")
  }

  test("a reply that stays malformed fails with the operation of the extractor that asked") {
    val schema = ExtractionSchema.simple(Seq("Person"), Nil)

    val freeForm = replies("no graph here")
    val freeFormError =
      new FreeFormExtractor(freeForm).extract("Alice.").left.toOption.get.asInstanceOf[ProcessingError]
    freeFormError.operation shouldBe "knowledge_graph_extraction"
    freeForm.calls should have size 2

    val guided = replies("no graph here")
    val guidedError =
      new SchemaGuidedExtractor(guided).extract("Alice.", schema).left.toOption.get.asInstanceOf[ProcessingError]
    guidedError.operation shouldBe "schema_guided_extraction"
    guided.calls should have size 2
  }

  test("extraction asks for JSON and refuses a reply cut at the output limit, without a retry") {
    val llm    = new Scripted((_, _) => Right(("""{"nodes": [{"id": "1", "lab""", FinishReason.Length)))
    val result = new FreeFormExtractor(llm).extract("Alice.")
    result.left.toOption.get.message should include("output limit")
    llm.calls should have size 1
    llm.calls.head._2.responseFormat shouldBe Some(ResponseFormat.Json)
  }

  test("a provider error is returned unchanged, without a retry") {
    val error = RateLimitError(ProviderId("provider"))
    val llm   = new Scripted((_, _) => Left(error))
    new FreeFormExtractor(llm).extract("Alice.") shouldBe Left(error)
    new CoreferenceResolver(llm).resolve("She works.") shouldBe Left(error)
    llm.calls should have size 2
  }

  // ─── coreference fallbacks ───────────────────────────────────────────────────────────────

  private val Text = "Alice founded Acme in 1999. She ran it for ten years before she sold it to Bob."

  test("coreference falls back to the original text when the rewrite is cut, empty, or far from its length") {
    val cut = new Scripted((_, _) => Right(("Alice founded Acme in 1999. Alice ran", FinishReason.Length)))
    new CoreferenceResolver(cut).resolve(Text) shouldBe Right(Text)
    new CoreferenceResolver(replies("")).resolve(Text) shouldBe Right(Text)
    new CoreferenceResolver(replies("I can't help with that.")).resolve(Text) shouldBe Right(Text)
    new CoreferenceResolver(replies(Text + (" Lorem ipsum." * 40))).resolve(Text) shouldBe Right(Text)
    val good = "Alice founded Acme in 1999. Alice ran Acme for ten years before Alice sold Acme to Bob."
    new CoreferenceResolver(replies(good)).resolve(Text) shouldBe Right(good)
  }

  // ─── long documents ──────────────────────────────────────────────────────────────────────

  test("TextChunks splits at paragraphs, then sentences, then spaces, within the limit") {
    TextChunks.split("short", 100) shouldBe Vector("short")
    val paragraphs = Seq("a" * 40, "b" * 40, "c" * 40).mkString("\n\n")
    TextChunks.split(paragraphs, 90) shouldBe Vector("a" * 40 + "\n\n" + "b" * 40, "c" * 40)
    val sentences = (1 to 10).map(i => s"Sentence number $i is here.").mkString(" ")
    val pieces    = TextChunks.split(sentences, 60)
    all(pieces.map(_.length)) should be <= 60
    pieces.foreach(_ should endWith("here."))
    pieces.mkString(" ") shouldBe sentences
    val word = "x" * 250
    all(TextChunks.split(word, 100).map(_.length)) should be <= 100
    TextChunks.split(word, 100).mkString shouldBe word
  }

  test("TextChunks never cuts a surrogate pair in half") {
    def lone(piece: String): Boolean =
      piece.nonEmpty && (Character.isLowSurrogate(piece.head) || Character.isHighSurrogate(piece.last))

    val emoji  = "\uD83D\uDE00" * 50 // 50 emoji, 100 UTF-16 units, no spaces
    val pieces = TextChunks.split(emoji, 7)
    pieces.filter(lone) shouldBe empty
    all(pieces.map(_.length)) should be <= 7
    pieces.mkString shouldBe emoji

    val single = TextChunks.split(emoji, 1)
    single should have size 50
    all(single) shouldBe "\uD83D\uDE00"

    TextChunks.split("x" * 25, 7) shouldBe Vector("x" * 7, "x" * 7, "x" * 7, "x" * 4)
  }

  test("a long document is extracted piece by piece, each piece's ids kept apart, through addDocument") {
    val llm = replies(OneNode)
    val config =
      ExtractionConfig(enableCoreference = false, enableEntityLinking = false, maxChunkChars = 50)
    val text       = Seq("Alice is here." * 3, "Alice again." * 3, "And Alice once more.").mkString("\n\n")
    val extraction = new MultiDocumentGraphBuilder(llm, config).extractDocuments(Seq(text -> DocumentSource("doc")))
    val graph      = extraction.toOption.get.graph
    llm.calls should have size 3
    graph.graph.nodes.keySet shouldBe Set("doc__c1.1", "doc__c2.1", "doc__c3.1")
    graph.nodeSources.values.toSet shouldBe Set(Set("doc"))
    llm.userTexts.foreach(_.length should be < 2000)
  }

  test("pieces of one document that name one entity merge when entity linking is on") {
    val llm        = replies(OneNode)
    val config     = ExtractionConfig(enableCoreference = false, maxChunkChars = 30)
    val text       = "Alice is a person.\n\nAlice is an engineer."
    val extraction = new MultiDocumentGraphBuilder(llm, config).extractDocuments(Seq(text -> DocumentSource("doc")))
    extraction.toOption.get.graph.graph.nodes.keySet shouldBe Set("doc__c1.1")
    extraction.toOption.get.linking.deterministicMerges shouldBe 1
  }

  test("what the parser dropped is reported per document") {
    val reply =
      """{"nodes": [{"id": "1", "label": "Person"}], "edges": [{"source": "1", "target": "ghost", "relationship": "R"}]}"""
    val config = ExtractionConfig(enableCoreference = false, enableEntityLinking = false)
    val extraction =
      new MultiDocumentGraphBuilder(replies(reply), config).extractDocuments(Seq("x" -> DocumentSource("d")))
    extraction.toOption.get.dropped("d").loneElement should include("ghost")
  }

  // ─── disambiguation ──────────────────────────────────────────────────────────────────────

  private def person(id: String, name: String): (String, Node) =
    id -> Node(id, "Person", Map("name" -> ujson.Str(name)))

  test("candidates pair names whose words are all among the other's, not substrings of a word") {
    val graph = Graph(
      Map(
        person("1", "Al"),
        person("2", "Alice Smith"),
        person("3", "Smith"),
        person("4", "Bob"),
        "5" -> Node("5", "Org", Map("name" -> ujson.Str("Smith")))
      ),
      Nil
    )
    new EntityLinker().findDisambiguationCandidates(graph).map { case (a, b) => (a.id, b.id) } shouldBe
      List(("2", "3"))
  }

  test("candidates are capped and asked about in batches; a failed or unreadable batch merges nothing") {
    val graph = Graph(
      Map(
        person("a1", "Jobs"),
        person("a2", "Steve Jobs"),
        person("b1", "Gates"),
        person("b2", "Bill Gates"),
        person("c1", "Musk"),
        person("c2", "Elon Musk")
      ),
      Nil
    )
    val llm = new Scripted((_, n) =>
      n match {
        case 1 => Right(("""{"merges": [{"pair": 1, "merge": true}]}""", FinishReason.Stop))
        case 2 => Left(ProcessingError("provider", "down"))
        case _ => Right(("not json", FinishReason.Stop))
      }
    )
    val (linked, report) =
      new EntityLinker(Some(llm), maxCandidates = 3, batchSize = 1).linkWithReport(graph).toOption.get
    llm.calls should have size 3
    llm.calls.foreach(_._2.responseFormat shouldBe Some(ResponseFormat.Json))
    linked.nodes.keySet shouldBe Set("a2", "b1", "b2", "c1", "c2")
    report.candidatePairs shouldBe 3
    report.batches shouldBe 3
    report.failedBatches.loneElement.message should include("down")
    report.malformedBatches shouldBe 1
    report.modelMerges shouldBe 1
    report.complete shouldBe false

    val capped = new EntityLinker(Some(replies("""{"merges": []}""")), maxCandidates = 2).linkWithReport(graph)
    capped.toOption.get._2.candidatesSkipped shouldBe 1
  }

  test("a disambiguation provider error leaves the deterministic result, reported, and extraction succeeds") {
    val llm = new Scripted((c, _) =>
      if (c.messages.exists(_.content.contains("entity disambiguation"))) Left(ProcessingError("provider", "down"))
      else
        Right(
          (
            """{"nodes": [{"id": "j", "label": "Person", "properties": {"name": "Jobs"}},
              |{"id": "s", "label": "Person", "properties": {"name": "Steve Jobs"}}], "edges": []}""".stripMargin,
            FinishReason.Stop
          )
        )
    )
    val config     = ExtractionConfig(enableCoreference = false, llmDisambiguation = true)
    val extraction = new MultiDocumentGraphBuilder(llm, config).extractDocuments(Seq("x" -> DocumentSource("d")))
    val result     = extraction.toOption.get
    result.graph.graph.nodes.keySet shouldBe Set("d__j", "d__s")
    result.linking.failedBatches should have size 1
  }

  // ─── the fence's escaping and extraction ─────────────────────────────────────────────────

  test("a document with -> and & is fenced escaped, and the reply's relations and echoed names read back unescaped") {
    val text = "AT&T -> acquired <Time Warner>. Alice -> works at AT&T."
    // what a model answers from the fenced, escaped text: names echoed escaped, relations as usual
    val reply =
      """{"nodes": [
        |  {"id": "att", "label": "Organization", "properties": {"name": "AT&amp;T"}},
        |  {"id": "tw", "label": "Organization", "properties": {"name": "&lt;Time Warner&gt;"}},
        |  {"id": "alice", "label": "Person", "properties": {"name": "Alice"}}],
        | "edges": [
        |  {"source": "att", "target": "tw", "relationship": "ACQUIRED"},
        |  {"source": "alice", "target": "att", "relationship": "WORKS_AT"}]}""".stripMargin
    val llm   = replies(reply)
    val graph = new FreeFormExtractor(llm).extract(text).toOption.get
    llm.userTexts.head should include("AT&amp;T -&gt; acquired &lt;Time Warner&gt;.")
    graph.edges.map(e => (e.source, e.relationship, e.target)).toSet shouldBe
      Set(("att", "ACQUIRED", "tw"), ("alice", "WORKS_AT", "att"))
    graph.nodes("att").properties("name") shouldBe ujson.Str("AT&T")
    graph.nodes("tw").properties("name") shouldBe ujson.Str("<Time Warner>")
  }

  test("a document that itself holds an escape sequence keeps the reply's text as written") {
    val reply = """{"nodes": [{"id": "1", "label": "Entity", "properties": {"name": "&amp;"}}], "edges": []}"""
    new FreeFormExtractor(replies(reply))
      .extract("The HTML entity &amp; is an ampersand.")
      .toOption
      .get
      .nodes("1")
      .properties("name") shouldBe ujson.Str("&amp;")
  }

  test("one entity named in two pieces of a long document is merged back by entity linking; apart without it") {
    val text  = "Alice is a person.\n\nAlice is an engineer."
    val doc   = Seq(text -> DocumentSource("doc"))
    val on    = ExtractionConfig(enableCoreference = false, maxChunkChars = 30)
    val off   = on.copy(enableEntityLinking = false)
    val built = new MultiDocumentGraphBuilder(replies(OneNode), on).extractDocuments(doc).toOption.get.graph
    built.graph.nodes.keySet shouldBe Set("doc__c1.1")
    built.nodeSources("doc__c1.1") shouldBe Set("doc")
    new MultiDocumentGraphBuilder(replies(OneNode), off)
      .extractDocuments(doc)
      .toOption
      .get
      .graph
      .graph
      .nodes
      .keySet shouldBe
      Set("doc__c1.1", "doc__c2.1")
  }
}
