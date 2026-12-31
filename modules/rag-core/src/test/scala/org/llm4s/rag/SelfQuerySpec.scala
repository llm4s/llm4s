package org.llm4s.rag

import org.llm4s.error.{ NetworkError, ValidationError }
import org.llm4s.llmconnect.{ EmbeddingClient, LLMClient }
import org.llm4s.llmconnect.model._
import org.llm4s.model.{ ModelRegistryService, ModelRegistryTestSupport }
import org.llm4s.testutil.MockEmbeddingProviders
import org.llm4s.trace.{ TraceEvent, Tracing }
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.llm4s.vectorstore.MetadataFilter
import org.llm4s.vectorstore.MetadataFilter.{ And, Equals, Gt, Gte, In, Lte }
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant
import scala.collection.mutable

/** The metadata filter a question names, taken out of it (#4675). */
class SelfQuerySpec extends AnyFlatSpec with Matchers with EitherValues {

  private given ModelRegistryService = ModelRegistryTestSupport.defaultService()

  /** Replies `reply` to every call, recording the conversations and options. */
  private class ScriptedClient(reply: Result[String]) extends LLMClient {
    val calls: mutable.Buffer[(Conversation, CompletionOptions)] = mutable.Buffer.empty
    override def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] = {
      calls += (conversation -> options)
      reply.map(text =>
        Completion(
          id = "c",
          created = Instant.EPOCH,
          model = ModelName("m"),
          message = AssistantMessage(text),
          usage = Some(TokenUsage(4, 3, 7))
        )
      )
    }
    override def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] = complete(conversation, options)
    override def contextWindow: Int     = 100000
    override def reserveCompletion: Int = 1000
  }

  private val fields = Seq(
    FilterField.number("year", "the year the policy is for", min = Some(2000), max = Some(2100)),
    FilterField.text("lang", "the language it is written in", allowed = Set("en", "fr")),
    FilterField.text("team", "the team that owns it")
  )

  private def read(reply: String) = SelfQuery.read("the question", reply, fields)

  "Reading a reply" should "take the question and AND every condition a declared field allows" in {
    val taken = read(
      """{"question": "refund rules", "conditions": [
        |  {"field": "year", "op": "eq", "value": 2024},
        |  {"field": "lang", "op": "in", "value": ["en", "fr"]},
        |  {"field": "team", "op": "eq", "value": "billing"}
        |]}""".stripMargin
    )
    taken.question shouldBe "refund rules"
    taken.filter shouldBe Some(
      And(And(MetadataFilter.between("year", 2024, 2024), In("lang", Set("en", "fr"))), Equals("team", "billing"))
    )
    taken.ignored shouldBe empty
  }

  it should "compare numbers as numbers, given as JSON numbers or as text" in {
    read("""{"question": "q", "conditions": [{"field": "year", "op": "gt", "value": "2020"}]}""").filter shouldBe
      Some(Gt("year", 2020))
    read("""{"question": "q", "conditions": [{"field": "year", "op": "GTE", "value": 2021.0}]}""").filter shouldBe
      Some(Gte("year", 2021))
    read("""{"question": "q", "conditions": [{"field": "year", "op": "lte", "value": 2100}]}""").filter shouldBe
      Some(Lte("year", 2100))
  }

  it should "leave out, and list, a condition no declared field allows" in {
    val rejected = Seq(
      """{"field": "tenant", "op": "eq", "value": "other"}""", // not declared
      """{"field": "lang", "op": "eq", "value": "de"}""",      // not an allowed value
      """{"field": "lang", "op": "gt", "value": "en"}""",      // not an operator text takes
      """{"field": "year", "op": "eq", "value": 1999}""",      // below the range
      """{"field": "year", "op": "eq", "value": "soon"}""",    // not a number
      """{"field": "year", "op": "in", "value": [2024]}""",    // not an operator numbers take
      """{"field": "lang", "op": "in", "value": ["en", 3]}""", // not all text
      """{"field": "lang", "op": "in", "value": []}""",        // matches nothing
      """{"field": "team", "op": "eq"}""",                     // no value
      """"just a string""""
    )
    val taken = read(s"""{"question": "q", "conditions": [${rejected.mkString(", ")}]}""")
    taken.filter shouldBe None
    taken.ignored should have size rejected.size
    taken.ignored.head should include("tenant")
  }

  it should "search with the question as it is, and no filter, past MaxConditions conditions (#4675)" in {
    def reply(n: Int) =
      s"""{"question": "q", "conditions": [${Seq
          .fill(n)("""{"field": "year", "op": "gte", "value": 2020}""")
          .mkString(", ")}]}"""
    val over = read(reply(SelfQuery.MaxConditions + 1))
    over.question shouldBe "the question"
    over.filter shouldBe None
    over.ignored.head should include(s"${SelfQuery.MaxConditions + 1} conditions")
    read(reply(SelfQuery.MaxConditions)).filter shouldBe defined
  }

  it should "read a single condition in place of a list, and fall back on conditions of any other shape" in {
    read("""{"question": "refunds", "conditions": {"field": "year", "op": "eq", "value": 2024}}""") shouldBe
      SelfQueryResult("refunds", Some(MetadataFilter.between("year", 2024, 2024)), Seq.empty)
    read("""{"question": "refunds", "conditions": null}""") shouldBe SelfQueryResult("refunds", None, Seq.empty)
    Seq("\"year = 2024\"", "2024", "true").foreach { conditions =>
      val taken = read(s"""{"question": "refunds", "conditions": $conditions}""")
      taken.question shouldBe "the question"
      taken.filter shouldBe None
      taken.ignored shouldBe Seq(ujson.read(conditions).render())
    }
  }

  it should "search with the question as it is when a condition is left out, keeping the rest of the filter" in {
    val taken = read(
      """{"question": "refund rules", "conditions": [
        |  {"field": "year", "op": "eq", "value": 1999},
        |  {"field": "team", "op": "eq", "value": "billing"}
        |]}""".stripMargin
    )
    taken.question shouldBe "the question"
    taken.filter shouldBe Some(Equals("team", "billing"))
    taken.ignored should have size 1
  }

  it should "take repeated values in an in, and operators in any locale" in {
    read("""{"question": "q", "conditions": [{"field": "lang", "op": "in", "value": ["en", "en"]}]}""").filter shouldBe
      Some(In("lang", Set("en")))
    val default = java.util.Locale.getDefault
    java.util.Locale.setDefault(java.util.Locale.forLanguageTag("tr-TR"))
    try
      read("""{"question": "q", "conditions": [{"field": "lang", "op": "IN", "value": ["fr"]}]}""").filter shouldBe
        Some(In("lang", Set("fr")))
    finally java.util.Locale.setDefault(default)
  }

  it should "not overflow the stack in the default store's search with MaxConditions conditions" in {
    val rag = RAG
      .buildWithClient(RAGConfig.default, EmbeddingClient(new MockEmbeddingProviders.BagOfWordsMock()))
      .value
    try {
      rag.ingestText("Refunds are paid within five days.", "a", Map("year" -> "2024")).value
      val conditions = Seq.fill(SelfQuery.MaxConditions)("""{"field": "year", "op": "gte", "value": 2020}""")
      val taken =
        SelfQuery.read("refunds", s"""{"question": "refunds", "conditions": [${conditions.mkString(", ")}]}""", fields)
      taken.ignored shouldBe empty
      rag.query(taken.question, taken.applyTo(RAGQueryOptions())).value.map(_.metadata("docId")) should contain("a")
    } finally rag.close()
  }

  it should "find the JSON inside a fenced block or prose" in {
    read("Here you go:\n```json\n{\"question\": \"refunds\", \"conditions\": []}\n```").question shouldBe "refunds"
  }

  it should "find the object past braces in the prose before it, and inside an array" in {
    val condition = """{"field": "team", "op": "eq", "value": "ops"}"""
    read(s"""For {team}: {"question": "refunds", "conditions": [$condition]}""") shouldBe
      SelfQueryResult("refunds", Some(Equals("team", "ops")), Seq.empty)
    read(s"""[{"question": "refunds", "conditions": [$condition]}]""") shouldBe
      SelfQueryResult("refunds", Some(Equals("team", "ops")), Seq.empty)
  }

  it should "search with the question as it is, not overflow the stack, for a reply nested too deep (#4675)" in {
    val deep                           = s"""{"question": "q", "conditions": [${"[" * 2000}${"]" * 2000}]}"""
    var taken: Option[SelfQueryResult] = None
    // a small stack, as a server's worker thread may have: 2,000 levels overflowed 1 MB before the bound
    val worker = new Thread(null, () => taken = Some(read(deep)), "self-query", 1L << 20)
    worker.start()
    worker.join()
    taken shouldBe Some(SelfQueryResult("the question", None, Seq.empty))
    // within the bound, a nested condition is still only left out
    val nested = s"""{"question": "q", "conditions": [${"[" * 400}${"]" * 400}]}"""
    read(nested).ignored should have size 1
  }

  it should "search with the question as it is, and no filter, when the reply is not the JSON asked for" in {
    Seq("no JSON at all", "{not json}", "[1, 2]", """{"question": "  ", "conditions": []}""", "").foreach { reply =>
      val taken = read(reply)
      taken.question shouldBe "the question"
      taken.filter shouldBe None
    }
    read("""{"conditions": [{"field": "team", "op": "eq", "value": "ops"}]}""") shouldBe
      SelfQueryResult("the question", Some(Equals("team", "ops")), Seq.empty)
  }

  "The prompt" should "describe each field, its values and its operators, and ask for JSON only" in {
    val prompt = SelfQuery.prompt(fields)
    prompt should include(
      "\"year\": the year the policy is for (number, from 2000.0 to 2100.0; operators eq, gt, gte, lt, lte)"
    )
    prompt should include("\"lang\": the language it is written in (text, one of: \"en\", \"fr\"; operators eq, in)")
    prompt should include("\"team\": the team that owns it (text; operators eq, in)")
    prompt should include("Answer with JSON only")
  }

  "SelfQuery.llm" should "ask once, the fields in the system message and the question as the user's, at temperature 0" in {
    val client = new ScriptedClient(Right("""{"question": "refunds", "conditions": []}"""))
    val sq     = SelfQuery.llm(client, fields).value
    sq.extract("refunds in 2024").value shouldBe SelfQueryResult("refunds", None, Seq.empty)
    client.calls should have size 1
    val (conversation, options) = client.calls.head
    conversation.messages.map(_.role) shouldBe Seq(MessageRole.System, MessageRole.User)
    conversation.messages.head.content shouldBe SelfQuery.prompt(fields)
    conversation.messages(1).content shouldBe "refunds in 2024"
    options.temperature shouldBe Some(0.0)
  }

  it should "fail with the client's error" in {
    val sq = SelfQuery.llm(new ScriptedClient(Left(NetworkError("down", None, "test"))), fields).value
    sq.extract("q").left.value shouldBe a[NetworkError]
  }

  it should "refuse no fields, too many, and two with one name" in {
    val client = new ScriptedClient(Right("{}"))
    SelfQuery.llm(client, Seq.empty).left.value shouldBe a[ValidationError]
    SelfQuery
      .llm(client, (0 to SelfQuery.MaxFields).map(i => FilterField.text(s"f$i", "x")))
      .left
      .value shouldBe a[ValidationError]
    SelfQuery.llm(client, Seq(FilterField.text("a", "x"), FilterField.number("a", "y"))).left.value.message should
      include("a")
  }

  private class Recording extends Tracing {
    val events: mutable.Buffer[TraceEvent]          = mutable.Buffer.empty
    def traceEvent(event: TraceEvent): Result[Unit] = { events += event; Right(()) }
    def usages: Seq[String] = events.collect { case e: TraceEvent.TokenUsageRecorded => e.operation }.toSeq
  }

  it should "tag its traced calls rag.selfquery" in {
    val tracer = new Recording
    val sq     = SelfQuery.llm(new ScriptedClient(Right("{}")), fields).value.withTracing(tracer)
    sq.extract("q").value
    tracer.usages shouldBe Seq("rag.selfquery")
    val plain = SelfQuery(q => Right(SelfQueryResult(q, None, Seq.empty)))
    plain.withTracing(tracer) shouldBe theSameInstanceAs(plain)
  }

  "Applying what was taken" should "AND it onto the caller's own filter, which it can only narrow" in {
    val own   = RAGQueryOptions().withFilter(Equals("tenant", "acme"))
    val found = SelfQueryResult("q", Some(Equals("year", "x")), Seq.empty)
    found.applyTo(own).filter shouldBe Some(And(Equals("tenant", "acme"), Equals("year", "x")))
    found.applyTo(RAGQueryOptions()).filter shouldBe Some(Equals("year", "x"))
    SelfQueryResult("q", None, Seq.empty).applyTo(own).filter shouldBe own.filter
  }

  "A RAG searched through a self-query" should "return only the chunks the question's filter names, inside the caller's" in {
    val rag = RAG
      .buildWithClient(RAGConfig.default.vectorOnly, EmbeddingClient(new MockEmbeddingProviders.BagOfWordsMock()))
      .value
    try {
      val text = "Refunds are paid within five days of the return arriving."
      for {
        (id, year, tenant) <- Seq(("a23", "2023", "acme"), ("a24", "2024", "acme"), ("g24", "2024", "globex"))
      } rag.ingestText(text, id, Map("year" -> year, "tenant" -> tenant)).value
      // the model names the year, and tries a tenant it was never offered
      val client = new ScriptedClient(
        Right(
          """{"question": "refunds paid", "conditions": [
            |  {"field": "year", "op": "eq", "value": 2024},
            |  {"field": "tenant", "op": "eq", "value": "globex"}
            |]}""".stripMargin
        )
      )
      val taken = SelfQuery.llm(client, fields).value.extract("refunds paid in the 2024 policy").value
      taken.ignored should have size 1
      val options = taken.applyTo(RAGQueryOptions().withFilter(Equals("tenant", "acme")).withTopK(10))
      rag.query(taken.question, options).value.map(_.metadata("docId")).distinct shouldBe Seq("a24")
    } finally rag.close()
  }
}
