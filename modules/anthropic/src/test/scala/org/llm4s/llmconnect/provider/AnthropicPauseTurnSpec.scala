package org.llm4s.llmconnect.provider

import org.llm4s.types.ProviderModelTypes.BaseUrl
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.security.Secret
import com.sun.net.httpserver.{ HttpExchange, HttpServer }
import org.llm4s.llmconnect.config.AnthropicConfig
import org.llm4s.llmconnect.model._
import org.llm4s.model.ModelRegistryService
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import scala.jdk.CollectionConverters._

/**
 * A turn the service pauses in its server-tool loop (`stop_reason` `pause_turn`, a long web search) is resumed by the
 * client (#3133): the paused content goes back unchanged as the assistant's, with no user message added, and the
 * replies come back as one completion. A turn still paused after `MaxPauseContinuations` continuations finishes
 * `Length`.
 */
class AnthropicPauseTurnSpec extends AnyFlatSpec with Matchers {

  private given ModelRegistryService = org.llm4s.model.ModelRegistryTestSupport.defaultService()

  private val testConfig = AnthropicConfig(
    apiKey = Secret("test-key"),
    model = ModelName("claude-sonnet-4-5"),
    baseUrl = BaseUrl("https://api.anthropic.com"),
    contextWindow = 200000,
    reserveCompletion = 4096
  ).withWebSearch(true)

  private val conversation = Conversation(Seq(UserMessage("What is new in Scala?")))

  /** A fake `/v1/messages` answering the n-th request with `replies(n)` (the last one once they run out). */
  private def withServer(replies: (String, String)*)(test: (String, () => List[ujson.Value]) => Any): Unit = {
    val seen   = new ConcurrentLinkedQueue[ujson.Value]()
    val count  = new AtomicInteger(0)
    val server = HttpServer.create(new InetSocketAddress("localhost", 0), 0)
    server.createContext(
      "/v1/messages",
      (exchange: HttpExchange) => {
        seen.add(ujson.read(new String(exchange.getRequestBody.readAllBytes(), StandardCharsets.UTF_8)))
        val (contentType, body) = replies(math.min(count.getAndIncrement(), replies.size - 1))
        val bytes               = body.getBytes(StandardCharsets.UTF_8)
        exchange.getResponseHeaders.add("Content-Type", contentType)
        exchange.sendResponseHeaders(200, bytes.length)
        exchange.getResponseBody.write(bytes)
        exchange.close()
      }
    )
    server.start()
    try test(s"http://localhost:${server.getAddress.getPort}", () => seen.asScala.toList)
    finally server.stop(0)
  }

  private val searchBlocks =
    """{"type":"server_tool_use","id":"srvtoolu_1","name":"web_search","input":{"query":"Scala news"}},
      |{"type":"web_search_tool_result","tool_use_id":"srvtoolu_1","content":[
      |  {"type":"web_search_result","url":"https://scala-lang.org/news","title":"Scala News",
      |   "encrypted_content":"enc","page_age":null}]}""".stripMargin

  private def reply(id: String, content: String, stop: String, input: Int, output: Int): (String, String) =
    "application/json" ->
      s"""{"id":"$id","type":"message","role":"assistant","model":"claude-sonnet-4-5",
         |"content":[$content],"stop_reason":"$stop","stop_sequence":null,
         |"usage":{"input_tokens":$input,"output_tokens":$output,"server_tool_use":{"web_search_requests":1}}}""".stripMargin

  private val pausedReply =
    reply("msg_1", s"""{"type":"text","text":"Searching. "},$searchBlocks""", "pause_turn", 10, 5)
  private val finalReply = reply("msg_2", """{"type":"text","text":"Scala 3.8 is out."}""", "end_turn", 30, 7)

  private def streamed(id: String, text: String, stop: String, input: Int, output: Int, search: Boolean) = {
    val searchEvents =
      if (!search) Seq.empty
      else
        Seq(
          "content_block_start" ->
            """{"type":"content_block_start","index":1,"content_block":{"type":"server_tool_use","id":"srvtoolu_1","name":"web_search","input":{}}}""",
          "content_block_delta" ->
            """{"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"{\"query\":\"Scala news\"}"}}""",
          "content_block_stop" -> """{"type":"content_block_stop","index":1}""",
          "content_block_start" ->
            """{"type":"content_block_start","index":2,"content_block":{"type":"web_search_tool_result","tool_use_id":"srvtoolu_1","content":[{"type":"web_search_result","url":"https://scala-lang.org/news","title":"Scala News","encrypted_content":"enc","page_age":null}]}}""",
          "content_block_stop" -> """{"type":"content_block_stop","index":2}"""
        )
    val events = Seq(
      "message_start" ->
        s"""{"type":"message_start","message":{"id":"$id","type":"message","role":"assistant","content":[],"model":"claude-sonnet-4-5","stop_reason":null,"stop_sequence":null,"usage":{"input_tokens":$input,"output_tokens":1}}}""",
      "content_block_start" ->
        """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":"","citations":[]}}""",
      "content_block_delta" ->
        s"""{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"$text"}}""",
      "content_block_stop" -> """{"type":"content_block_stop","index":0}"""
    ) ++ searchEvents ++ Seq(
      "message_delta" ->
        s"""{"type":"message_delta","delta":{"stop_reason":"$stop","stop_sequence":null},"usage":{"output_tokens":$output}}""",
      "message_stop" -> """{"type":"message_stop"}"""
    )
    "text/event-stream" -> events.map((event, data) => s"event: $event\ndata: $data\n\n").mkString
  }

  private val streamedPause = streamed("msg_s1", "Searching. ", "pause_turn", 10, 5, search = true)
  private val streamedFinal = streamed("msg_s2", "Scala 3.8 is out.", "end_turn", 30, 7, search = false)

  private def client(baseUrl: String, config: AnthropicConfig = testConfig) =
    new AnthropicClient(config.withBaseUrl(BaseUrl(baseUrl)))

  private def withFastUsage(reply: (String, String)): (String, String) =
    reply._1 -> reply._2.replace(""""usage":{""", """"usage":{"speed":"fast",""")

  /** The resumed request: the original messages, then the paused content as the assistant's, and nothing after it. */
  private def checkResumed(first: ujson.Value, resumed: ujson.Value): Unit = {
    val messages = resumed("messages").arr
    messages.init shouldBe first("messages").arr
    messages.last("role").str shouldBe "assistant"
    messages.last("content").arr.map(_("type").str) shouldBe
      Seq("text", "server_tool_use", "web_search_tool_result")
    messages.last("content")(1)("id").str shouldBe "srvtoolu_1"
    messages.last("content")(2)("tool_use_id").str shouldBe "srvtoolu_1"
  }

  "complete" should "resume a paused turn and return the whole turn as one completion" in {
    withServer(pausedReply, finalReply) { (baseUrl, seen) =>
      val completion = client(baseUrl).complete(conversation, CompletionOptions()).fold(e => fail(e.message), identity)
      completion.content shouldBe "Searching. Scala 3.8 is out."
      completion.finishReason shouldBe FinishReason.Stop
      completion.id shouldBe "msg_2"
      completion.usage.map(u => (u.promptTokens, u.completionTokens)) shouldBe Some((40, 12))
      val requests = seen()
      requests should have size 2
      checkResumed(requests.head, requests(1))
    }
  }

  it should "price each round at the speed Anthropic reports for it" in {
    val config  = testConfig.withModel(ModelName("claude-opus-5-5"))
    val options = CompletionOptions().withServiceTier(ServiceTier.Fast)
    // 10 input and 5 output tokens at twice the rate, then 30 input and 7 output tokens at standard rates.
    val expected = Some(BigDecimal("0.00054"))

    withServer(withFastUsage(pausedReply), finalReply) { (baseUrl, _) =>
      client(baseUrl, config).complete(conversation, options).map(_.estimatedCost) shouldBe Right(expected)
    }
    withServer(withFastUsage(streamedPause), streamedFinal) { (baseUrl, _) =>
      client(baseUrl, config).streamComplete(conversation, options)(_ => ()).map(_.estimatedCost) shouldBe Right(
        expected
      )
    }
  }

  it should "give up after MaxPauseContinuations continuations and finish Length" in {
    withServer(pausedReply) { (baseUrl, seen) =>
      val completion = client(baseUrl).complete(conversation, CompletionOptions()).fold(e => fail(e.message), identity)
      completion.finishReason shouldBe FinishReason.Length
      seen() should have size (AnthropicClient.MaxPauseContinuations + 1)
      // each continuation sends every paused round's content back
      seen().last("messages").arr.last("content").arr should have size (3L * AnthropicClient.MaxPauseContinuations)
    }
  }

  it should "send a turn that is not paused once" in {
    withServer(finalReply) { (baseUrl, seen) =>
      client(baseUrl).complete(conversation, CompletionOptions()).map(_.content) shouldBe Right("Scala 3.8 is out.")
      seen() should have size 1
    }
  }

  "streamComplete" should "resume a paused turn, streaming every round and finishing once" in {
    withServer(streamedPause, streamedFinal) { (baseUrl, seen) =>
      val chunks = List.newBuilder[StreamedChunk]
      val completion = client(baseUrl)
        .streamComplete(conversation, CompletionOptions())(c => chunks += c)
        .fold(e => fail(e.message), identity)
      completion.content shouldBe "Searching. Scala 3.8 is out."
      completion.finishReason shouldBe FinishReason.Stop
      completion.usage.map(u => (u.promptTokens, u.completionTokens)) shouldBe Some((40, 12))
      chunks.result().flatMap(_.contentDelta).mkString shouldBe "Searching. Scala 3.8 is out."
      chunks.result().flatMap(_.finishReason) shouldBe Seq(FinishReason.Stop)
      chunks.result().flatMap(_.toolCallDelta) shouldBe empty
      val requests = seen()
      requests should have size 2
      checkResumed(requests.head, requests(1))
    }
  }

  it should "give up after MaxPauseContinuations continuations and finish Length" in {
    withServer(streamedPause) { (baseUrl, seen) =>
      val chunks = List.newBuilder[StreamedChunk]
      val completion = client(baseUrl)
        .streamComplete(conversation, CompletionOptions())(c => chunks += c)
        .fold(e => fail(e.message), identity)
      completion.finishReason shouldBe FinishReason.Length
      chunks.result().flatMap(_.finishReason) shouldBe Seq(FinishReason.Length)
      seen() should have size (AnthropicClient.MaxPauseContinuations + 1)
    }
  }
}
