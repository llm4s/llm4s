package org.llm4s.testkit

import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.error.{ AuthenticationError, LLMError, RateLimitError, TimeoutError }
import org.llm4s.llmconnect.model._
import org.llm4s.reliability.{ ReliabilityConfig, ReliableClient }
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.{ CountDownLatch, Executors, TimeUnit }
import java.util.concurrent.atomic.AtomicInteger
import scala.collection.mutable.ArrayBuffer
import scala.concurrent.duration._
import scala.util.Using

class ScriptedLLMClientSpec extends AnyFlatSpec with Matchers with EitherValues {

  private def conversation(text: String): Conversation = Conversation(Seq(UserMessage(text)))
  private val options                                  = CompletionOptions()

  private def ask(client: ScriptedLLMClient, text: String): Either[LLMError, Completion] =
    client.complete(conversation(text), options)

  private def unscripted(result: Either[LLMError, Completion]): String = {
    val error = result.left.value
    error shouldBe a[UnscriptedCallError]
    error.message
  }

  "ScriptedLLMClient.sequence" should "answer each call with the next reply, in order" in {
    val client = ScriptedLLMClient.sequence(Reply.text("one"), Reply.text("two"), Reply.text("three"))
    List("a", "b", "c").map(q => ask(client, q).value.content) shouldBe List("one", "two", "three")
  }

  it should "build a completion from the reply" in {
    val usage  = TokenUsage(promptTokens = 10, completionTokens = 5, totalTokens = 15)
    val client = ScriptedLLMClient.sequence(Reply.text("hi").withModel("gpt-test").withUsage(usage))
    val result = ask(client, "q").value
    result.content shouldBe "hi"
    result.message shouldBe AssistantMessage("hi")
    result.model shouldBe ModelName("gpt-test")
    result.usage shouldBe Some(usage)
    result.toolCalls shouldBe empty
    result.id shouldBe "scripted-1"
  }

  it should "report the default model and no usage unless the reply sets them" in {
    val result = ask(ScriptedLLMClient.sequence(Reply.text("hi")), "q").value
    result.model.asString shouldBe Reply.DefaultModel
    result.usage shouldBe None
  }

  it should "return a tool-call reply as tool calls on both the completion and its message, numbering empty ids" in {
    val client = ScriptedLLMClient.sequence(
      Reply.text("first"),
      Reply.toolCalls(
        ToolCall(ToolCallId(""), "one", ujson.Obj("a" -> 1)),
        ToolCall(ToolCallId("keep"), "two", ujson.Obj())
      )
    )
    ask(client, "q1").value
    val result = ask(client, "q2").value
    result.toolCalls shouldBe List(
      ToolCall(ToolCallId("call-2-1"), "one", ujson.Obj("a" -> 1)),
      ToolCall(ToolCallId("keep"), "two", ujson.Obj())
    )
    result.message.toolCalls shouldBe result.toolCalls
    result.message.text shouldBe None
    result.content shouldBe ""
  }

  it should "keep the text of an answer that also calls a tool" in {
    val reply  = Reply.toolCall("t").withContent("let me check")
    val result = ask(ScriptedLLMClient.sequence(reply), "q").value
    result.content shouldBe "let me check"
    result.message.text shouldBe Some("let me check")
    result.toolCalls.map(_.name) shouldBe List("t")
  }

  it should "return the error of a failure reply, exactly as given" in {
    val rateLimit = RateLimitError(ProviderId("openai"))
    val timeout   = TimeoutError("slow", 30.seconds, "complete")
    val auth      = AuthenticationError(ProviderId("openai"), "bad key")
    val client    = ScriptedLLMClient.sequence(Reply.failure(rateLimit), Reply.failure(timeout), Reply.failure(auth))
    List("a", "b", "c").map(q => ask(client, q).left.value) shouldBe List(rateLimit, timeout, auth)
  }

  it should "fail a call past the end of the script and say which call, how long the script was, and what was asked" in {
    val client = ScriptedLLMClient.sequence(Reply.text("one"), Reply.text("two"))
    ask(client, "a").value
    ask(client, "b").value
    val message = unscripted(ask(client, "What is the capital of France?"))
    message should include("call 3")
    message should include("the script has 2 replies")
    message should include("What is the capital of France?")
    message should include("user")
  }

  it should "return the unscripted call as a typed error a test can match on" in {
    val client = ScriptedLLMClient.sequence(Reply.text("one"))
    ask(client, "a").value
    ask(client, "b").left.value match {
      case e: UnscriptedCallError =>
        e.callNumber shouldBe 2
        e.reason shouldBe "the script has 1 reply"
        e.lastMessage shouldBe Some("user: \"b\"")
        e.context shouldBe Map("callNumber" -> "2")
        e.isRetryable shouldBe false
        e shouldBe UnscriptedCallError(2, "the script has 1 reply", Some("user: \"b\""))
      case other => fail(s"expected an UnscriptedCallError, got $other")
    }
  }

  it should "say 'reply' for a one-reply script" in {
    val client = ScriptedLLMClient.sequence(Reply.text("one"))
    ask(client, "a").value
    unscripted(ask(client, "b")) should include("the script has 1 reply")
  }

  it should "fail every call of an empty script and name the empty conversation" in {
    val client  = ScriptedLLMClient.sequence()
    val message = unscripted(client.complete(Conversation(Seq.empty), options))
    message should include("call 1")
    message should include("the script has 0 replies")
    message should include("the conversation has no messages")
  }

  it should "cut a long last message in the failure text" in {
    val long    = "x" * 200
    val message = unscripted(ask(ScriptedLLMClient.sequence(), long))
    message should include("x" * 77 + "...")
    (message should not).include("x" * 78)
  }

  it should "record a call it could not answer" in {
    val client = ScriptedLLMClient.sequence()
    ask(client, "a")
    client.callCount shouldBe 1
  }

  "ScriptedLLMClient.respondingTo" should "choose the reply from the conversation, whatever came before" in {
    val client = ScriptedLLMClient.respondingTo {
      case c if c.messages.lastOption.exists(_.content.contains("capital")) => Reply.text("Paris")
      case c if c.messages.lastOption.exists(_.content.contains("weather")) => Reply.text("sunny")
    }
    ask(client, "the weather?").value.content shouldBe "sunny"
    ask(client, "the capital?").value.content shouldBe "Paris"
    ask(client, "the weather again?").value.content shouldBe "sunny"
  }

  it should "use the first case that matches" in {
    val client = ScriptedLLMClient.respondingTo {
      case c if c.messages.nonEmpty => Reply.text("first")
      case _                        => Reply.text("second")
    }
    ask(client, "q").value.content shouldBe "first"
  }

  it should "fail a conversation no case matches, naming the call and the last message" in {
    val client  = ScriptedLLMClient.respondingTo { case c if c.messages.isEmpty => Reply.text("never") }
    val message = unscripted(ask(client, "an unexpected question"))
    message should include("call 1")
    message should include("no rule matched")
    message should include("an unexpected question")
  }

  "ScriptedLLMClient.always" should "give every call the same reply" in {
    val client = ScriptedLLMClient.always(Reply.text("same"))
    (1 to 5).map(i => ask(client, s"q$i").value.content).toSet shouldBe Set("same")
  }

  "the recorded calls" should "hold each request in order with its conversation and options" in {
    val client = ScriptedLLMClient.sequence(Reply.text("a"), Reply.text("b"))
    val first  = conversation("first question")
    val second = Conversation(Seq(SystemMessage("be brief"), UserMessage("second question")))
    val opts   = CompletionOptions().withTemperature(0.25)
    client.complete(first, options)
    client.complete(second, opts)
    client.callCount shouldBe 2
    client.calls.map(_.conversation) shouldBe Vector(first, second)
    client.calls.map(_.options) shouldBe Vector(options, opts)
    client.calls.map(_.streamed) shouldBe Vector(false, false)
    client.lastCall.map(_.conversation) shouldBe Some(second)
  }

  it should "start empty" in {
    val client = ScriptedLLMClient.sequence(Reply.text("a"))
    client.calls shouldBe empty
    client.callCount shouldBe 0
    client.lastCall shouldBe None
  }

  it should "mark a request that came through streamComplete" in {
    val client = ScriptedLLMClient.sequence(Reply.text("a"), Reply.text("b"))
    client.complete(conversation("q1"), options)
    client.streamComplete(conversation("q2"), options)(_ => ())
    client.calls.map(_.streamed) shouldBe Vector(false, true)
  }

  "RecordedCall.lastUserText" should "be the last user message even when other messages follow it" in {
    val call = RecordedCall(
      Conversation(
        Seq(
          UserMessage("early"),
          UserMessage("the question"),
          AssistantMessage("a reply"),
          ToolMessage("42", ToolCallId("call-1"))
        )
      ),
      options
    )
    call.lastUserText shouldBe Some("the question")
    call.messages.size shouldBe 4
  }

  it should "be empty for a conversation without a user message" in {
    RecordedCall(Conversation(Seq(SystemMessage("s"))), options).lastUserText shouldBe None
  }

  "streamComplete" should "replay the text in chunks of at most chunkSize characters that join back to the text" in {
    val client = ScriptedLLMClient.sequence(Reply.text("abcdefghij")).withChunkSize(3)
    val chunks = ArrayBuffer.empty[StreamedChunk]
    val result = client.streamComplete(conversation("q"), options)(chunks += _).value
    chunks.flatMap(_.contentDelta).toList shouldBe List("abc", "def", "ghi", "j")
    chunks.flatMap(_.contentDelta).mkString shouldBe "abcdefghij"
    result.content shouldBe "abcdefghij"
  }

  it should "never cut a surrogate pair across two chunks (#4068)" in {
    val cake   = "\uD83C\uDF82" // a cake emoji: one code point, two chars; the default cut at 16 falls between them
    val text   = s"Here's a cake: $cake, enjoy."
    val client = ScriptedLLMClient.sequence(Reply.text(text))
    val chunks = ArrayBuffer.empty[StreamedChunk]
    client.streamComplete(conversation("q"), options)(chunks += _).value
    val deltas = chunks.flatMap(_.contentDelta).toList
    deltas.mkString shouldBe text
    deltas.foreach(delta => new String(delta.getBytes("UTF-8"), "UTF-8") shouldBe delta)
  }

  it should "stream an emoji whole, as one chunk of two chars, when chunkSize is 1 (#4068)" in {
    val cake   = "\uD83C\uDF82" // the same emoji, written as its two chars
    val client = ScriptedLLMClient.sequence(Reply.text(s"a${cake}b")).withChunkSize(1)
    val chunks = ArrayBuffer.empty[StreamedChunk]
    client.streamComplete(conversation("q"), options)(chunks += _).value
    chunks.flatMap(_.contentDelta).toList shouldBe List("a", cake, "b")
  }

  it should "end with one chunk that carries the finish reason 'stop'" in {
    val client = ScriptedLLMClient.sequence(Reply.text("hello"))
    val chunks = ArrayBuffer.empty[StreamedChunk]
    client.streamComplete(conversation("q"), options)(chunks += _).value
    chunks.last.finishReason shouldBe Some(FinishReason.Stop)
    chunks.last.contentDelta shouldBe None
    chunks.init.flatMap(_.finishReason) shouldBe empty
  }

  it should "emit each tool call as a chunk and finish with 'tool_calls'" in {
    val client = ScriptedLLMClient.sequence(
      Reply.toolCalls(ToolCall(ToolCallId(""), "one", ujson.Obj()), ToolCall(ToolCallId(""), "two", ujson.Obj()))
    )
    val chunks = ArrayBuffer.empty[StreamedChunk]
    val result = client.streamComplete(conversation("q"), options)(chunks += _).value
    chunks.flatMap(_.toolCallDelta).map(_.name).toList shouldBe List("one", "two")
    chunks.flatMap(_.toolCallDelta).map(_.id).toList shouldBe List("call-1-1", "call-1-2")
    chunks.last.finishReason shouldBe Some(FinishReason.ToolCalls)
    chunks.flatMap(_.contentDelta) shouldBe empty
    result.toolCalls.map(_.id) shouldBe List("call-1-1", "call-1-2")
    result.finishReason shouldBe FinishReason.ToolCalls
  }

  // RFC 0009: the same scripted reply has the same reason from complete and from a stream
  it should "report ToolCalls for a reply with calls and Stop for text, from complete as from a stream" in {
    val client =
      ScriptedLLMClient.sequence(Reply.toolCalls(ToolCall(ToolCallId(""), "one", ujson.Obj())), Reply.text("done"))
    client.complete(conversation("q"), options).value.finishReason shouldBe FinishReason.ToolCalls
    client.complete(conversation("q"), options).value.finishReason shouldBe FinishReason.Stop
  }

  it should "give every chunk the id of the completion" in {
    val client = ScriptedLLMClient.sequence(Reply.text("abcd")).withChunkSize(2)
    val chunks = ArrayBuffer.empty[StreamedChunk]
    val result = client.streamComplete(conversation("q"), options)(chunks += _).value
    chunks.map(_.id).toSet shouldBe Set(result.id)
  }

  it should "return the same completion complete would" in {
    val reply     = Reply.text("same").withModel("m")
    val streamed  = ScriptedLLMClient.sequence(reply).streamComplete(conversation("q"), options)(_ => ()).value
    val completed = ScriptedLLMClient.sequence(reply).complete(conversation("q"), options).value
    streamed shouldBe completed
  }

  it should "send no chunk for a failure reply" in {
    val client = ScriptedLLMClient.sequence(Reply.failure(RateLimitError(ProviderId("p"))))
    val chunks = ArrayBuffer.empty[StreamedChunk]
    client.streamComplete(conversation("q"), options)(chunks += _).left.value shouldBe RateLimitError(ProviderId("p"))
    chunks shouldBe empty
  }

  it should "send no chunk for an unscripted call" in {
    val chunks = ArrayBuffer.empty[StreamedChunk]
    unscripted(ScriptedLLMClient.sequence().streamComplete(conversation("q"), options)(chunks += _))
    chunks shouldBe empty
  }

  it should "send no text chunk for a reply with empty text" in {
    val chunks = ArrayBuffer.empty[StreamedChunk]
    ScriptedLLMClient.sequence(Reply.text("")).streamComplete(conversation("q"), options)(chunks += _).value
    chunks.map(_.finishReason) shouldBe List(Some(FinishReason.Stop))
  }

  "the configuration" should "report a 128000-token context window and reserve 4096 by default" in {
    val client = ScriptedLLMClient.sequence()
    client.contextWindow shouldBe 128000
    client.reserveCompletion shouldBe 4096
    client.chunkSize shouldBe 16
  }

  it should "change through the with* methods, each on a fresh client with no recorded calls and the same script" in {
    val client = ScriptedLLMClient.sequence(Reply.text("one"), Reply.text("two"))
    ask(client, "q").value
    val changed = client.withContextWindow(1000)
    changed.contextWindow shouldBe 1000
    changed.reserveCompletion shouldBe 4096
    changed.callCount shouldBe 0
    ask(changed, "q").value.content shouldBe "one"
    client.withReserveCompletion(50).reserveCompletion shouldBe 50
    client.withReserveCompletion(50).contextWindow shouldBe 128000
    client.withChunkSize(5).chunkSize shouldBe 5
    client.callCount shouldBe 1
  }

  it should "treat a chunk size below 1 as 1" in {
    ScriptedLLMClient.sequence().withChunkSize(0).chunkSize shouldBe 1
    ScriptedLLMClient.sequence().withChunkSize(-4).chunkSize shouldBe 1
  }

  it should "compute the context budget from the window and the reserve" in {
    val client = ScriptedLLMClient.sequence().withContextWindow(10000).withReserveCompletion(1000)
    client.contextWindow - client.reserveCompletion shouldBe 9000
  }

  "a ScriptedLLMClient under ReliableClient" should "be retried after a rate limit and then succeed" in {
    val scripted = ScriptedLLMClient.sequence(Reply.failure(RateLimitError(ProviderId("p"))), Reply.text("recovered"))
    val reliable = ReliableClient(scripted, "p", ReliabilityConfig.default).withSleep(_ => ())
    reliable.complete(conversation("q"), options).value.content shouldBe "recovered"
    scripted.callCount shouldBe 2
  }

  it should "not retry an authentication error" in {
    val scripted =
      ScriptedLLMClient.sequence(Reply.failure(AuthenticationError(ProviderId("p"), "bad key")), Reply.text("unused"))
    val reliable = ReliableClient(scripted, "p", ReliabilityConfig.default).withSleep(_ => ())
    reliable.complete(conversation("q"), options).left.value shouldBe an[AuthenticationError]
    scripted.callCount shouldBe 1
  }

  it should "not retry a call the script has no reply for" in {
    val scripted = ScriptedLLMClient.sequence()
    val reliable = ReliableClient(scripted, "p", ReliabilityConfig.default).withSleep(_ => ())
    reliable.complete(conversation("q"), options).left.value shouldBe an[UnscriptedCallError]
    scripted.callCount shouldBe 1
  }

  "concurrent calls" should "each receive their own position in the script and all be recorded" in {
    val threads   = 8
    val perThread = 50
    val total     = threads * perThread
    val client    = ScriptedLLMClient.sequence((1 to total).map(i => Reply.text(s"reply-$i"))*)
    val start     = new CountDownLatch(1)
    val answers   = new java.util.concurrent.ConcurrentLinkedQueue[String]()
    val errors    = new AtomicInteger(0)
    Using.resource(Executors.newFixedThreadPool(threads)) { pool =>
      val futures = (1 to threads).map { t =>
        pool.submit(new Runnable {
          override def run(): Unit = {
            start.await()
            (1 to perThread).foreach { i =>
              client.complete(conversation(s"t$t-$i"), options) match {
                case Right(c) => answers.add(c.content); ()
                case Left(_)  => errors.incrementAndGet(); ()
              }
            }
          }
        })
      }
      start.countDown()
      futures.foreach(_.get(60, TimeUnit.SECONDS))
    }
    errors.get shouldBe 0
    val received = answers.toArray.map(_.toString).toList
    received.size shouldBe total
    received.toSet shouldBe (1 to total).map(i => s"reply-$i").toSet
    client.callCount shouldBe total
    client.calls.map(_.conversation.messages.head.content).toSet.size shouldBe total
  }

  "ScriptedLLMClient.unusedReplies" should "list the replies of the script no call has used yet, in order" in {
    val second = Reply.text("two")
    val third  = Reply.toolCall("get_weather", """{"city": "Oslo"}""")
    val client = ScriptedLLMClient.sequence(Reply.text("one"), second, third)
    client.unusedReplies shouldBe Vector(Reply.text("one"), second, third)
    client.remaining shouldBe 3
    ask(client, "a")
    client.unusedReplies shouldBe Vector(second, third)
    client.remaining shouldBe 2
    ask(client, "b")
    ask(client, "c")
    client.unusedReplies shouldBe empty
    client.remaining shouldBe 0
  }

  it should "count a streamed call and a call that returned a scripted failure as using their reply" in {
    val client = ScriptedLLMClient.sequence(Reply.failure(RateLimitError(ProviderId("openai"))), Reply.text("streamed"))
    ask(client, "a").isLeft shouldBe true
    client.streamComplete(conversation("b"), options)(_ => ()).value.content shouldBe "streamed"
    client.remaining shouldBe 0
    client.assertExhausted() shouldBe Right(())
  }

  it should "stay empty after calls past the end of the script" in {
    val client = ScriptedLLMClient.sequence(Reply.text("only"))
    ask(client, "a")
    ask(client, "b").isLeft shouldBe true
    client.remaining shouldBe 0
    client.assertExhausted() shouldBe Right(())
  }

  it should "be empty for a client without a fixed script" in {
    val ruled = ScriptedLLMClient.respondingTo { case _ => Reply.text("x") }
    val same  = ScriptedLLMClient.always(Reply.text("x"))
    List(ruled, same).foreach { client =>
      client.unusedReplies shouldBe empty
      client.remaining shouldBe 0
      client.assertExhausted() shouldBe Right(())
    }
  }

  it should "start again from the whole script on a fresh client from a with* method" in {
    val client = ScriptedLLMClient.sequence(Reply.text("one"), Reply.text("two"))
    ask(client, "a")
    client.remaining shouldBe 1
    client.withContextWindow(1000).remaining shouldBe 2
    client.withReserveCompletion(100).remaining shouldBe 2
    client.withChunkSize(4).remaining shouldBe 2
  }

  "ScriptedLLMClient.assertExhausted" should "name every unused reply with its position in the script" in {
    val client = ScriptedLLMClient.sequence(
      Reply.text("first"),
      Reply.toolCall("get_weather", """{"city": "Oslo"}"""),
      Reply.text("It is 21 degrees in Oslo.")
    )
    ask(client, "a")
    client.assertExhausted().left.value shouldBe
      """2 of 3 scripted replies were not used (the code under test made 1 call):
        |  reply 2: tool call get_weather({"city":"Oslo"})
        |  reply 3: text "It is 21 degrees in Oslo."""".stripMargin
  }

  it should "say so when one reply was not used and no call was made" in {
    ScriptedLLMClient.sequence(Reply.text("never")).assertExhausted().left.value shouldBe
      """1 of 1 scripted replies was not used (the code under test made 0 calls):
        |  reply 1: text "never"""".stripMargin
  }

  it should "describe a failure, an empty answer and a reply with text and several tool calls" in {
    val client = ScriptedLLMClient.sequence(
      Reply.text("used"),
      Reply.text("used"),
      Reply.failure(RateLimitError(ProviderId("openai"))),
      Reply(),
      Reply.text("Checking.").withToolCall("get_weather", """{"city": "Oslo"}""").withToolCall("get_time")
    )
    ask(client, "a")
    ask(client, "b")
    val message = client.assertExhausted().left.value
    message should startWith("3 of 5 scripted replies were not used (the code under test made 2 calls):")
    message should include(
      s"  reply 3: failure RateLimitError: ${ScriptedLLMClient.preview(RateLimitError(ProviderId("openai")).message)}"
    )
    message should include("""  reply 4: text """"")
    message should include(
      """  reply 5: text "Checking.", tool call get_weather({"city":"Oslo"}), tool call get_time({})"""
    )
  }
}
