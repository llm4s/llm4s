package org.llm4s.llmconnect.provider

import org.llm4s.types.ProviderModelTypes.BaseUrl
import org.llm4s.types.ProviderModelTypes.ModelName
import com.sun.net.httpserver.HttpServer
import org.llm4s.llmconnect.config.AnthropicConfig
import org.llm4s.llmconnect.model.*
import org.llm4s.model.ModelRegistryService
import org.llm4s.security.Secret
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicReference

/** `CompletionOptions.serviceTier` as the Messages API's `service_tier` (#2726). */
class AnthropicServiceTierSpec extends AnyFlatSpec with Matchers {

  private given ModelRegistryService = org.llm4s.model.ModelRegistryTestSupport.defaultService()

  private def replyServedAt(usageFields: String, inputTokens: Int = 10, outputTokens: Int = 1) =
    s"""{"id":"m","type":"message","role":"assistant","model":"x","content":[{"type":"text","text":"ok"}],
      |"stop_reason":"end_turn","stop_sequence":null,
      |"usage":{"input_tokens":$inputTokens,"output_tokens":$outputTokens$usageFields}}""".stripMargin

  private val reply = replyServedAt("")

  /** A recorded stream whose `message_start` usage names `tier`. */
  private def streamServedAt(
    tier: String,
    startUsageFields: String = "",
    deltaUsageFields: String = "",
    inputTokens: Int = 10,
    outputTokens: Int = 2
  ): String =
    List(
      "message_start" -> (s"""{"type":"message_start","message":{"id":"m","type":"message","role":"assistant",""" +
        s""""model":"x","content":[],"stop_reason":null,"stop_sequence":null,""" +
        s""""usage":{"input_tokens":$inputTokens,"output_tokens":1,"service_tier":"$tier"$startUsageFields}}}"""),
      "content_block_start" -> """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
      "content_block_delta" -> """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"ok"}}""",
      "content_block_stop"  -> """{"type":"content_block_stop","index":0}""",
      "message_delta" -> ("""{"type":"message_delta","delta":{"stop_reason":"end_turn","stop_sequence":null},""" +
        s""""usage":{"output_tokens":$outputTokens$deltaUsageFields}}"""),
      "message_stop" -> """{"type":"message_stop"}"""
    ).map((event, data) => s"event: $event\ndata: $data\n\n").mkString

  final private case class SentRequest(body: ujson.Value, betaHeader: Option[String])

  /** The request body `complete` sends for `options`, and the completion. */
  private def sent(options: CompletionOptions): (ujson.Value, Completion) = {
    val (body, completion) = exchange(options, stream = false)
    (body.body, completion.toOption.get)
  }

  /** The request body `complete`, or `streamComplete`, sends for `options`, and what it returned. */
  private def exchange(
    options: CompletionOptions,
    stream: Boolean,
    response: String = reply,
    contentType: String = "application/json",
    model: String = "claude-sonnet-4-6",
    headers: Map[String, String] = Map.empty
  ): (SentRequest, org.llm4s.types.Result[Completion]) = {
    val seen   = new AtomicReference[SentRequest]()
    val server = HttpServer.create(new InetSocketAddress("localhost", 0), 0)
    server.createContext(
      "/v1/messages",
      exchange => {
        val body = ujson.read(new String(exchange.getRequestBody.readAllBytes(), StandardCharsets.UTF_8))
        seen.set(SentRequest(body, Option(exchange.getRequestHeaders.getFirst("anthropic-beta"))))
        val bytes = response.getBytes(StandardCharsets.UTF_8)
        exchange.getResponseHeaders.add("Content-Type", contentType)
        exchange.sendResponseHeaders(200, bytes.length)
        exchange.getResponseBody.write(bytes)
        exchange.close()
      }
    )
    server.start()
    try {
      val config = AnthropicConfig(
        apiKey = Secret("test-key"),
        model = ModelName(model),
        baseUrl = BaseUrl(s"http://localhost:${server.getAddress.getPort}"),
        contextWindow = 200000,
        reserveCompletion = 4096
      ).withHeaders(headers)
      val client       = new AnthropicClient(config)
      val conversation = Conversation(Seq(UserMessage("Hi")))
      val completion =
        if (stream) client.streamComplete(conversation, options)(_ => ()) else client.complete(conversation, options)
      (seen.get(), completion)
    } finally server.stop(0)
  }

  "serviceTier" should "send Auto as auto and Default as standard_only, reporting nothing" in {
    val (auto, autoCompletion) = sent(CompletionOptions().withServiceTier(ServiceTier.Auto))
    auto("service_tier").str shouldBe "auto"
    autoCompletion.adjustments shouldBe Nil
    sent(CompletionOptions().withServiceTier(ServiceTier.Default))._1("service_tier").str shouldBe "standard_only"
  }

  it should "send Priority as auto, which uses Priority Tier where there is a commitment, and report it" in {
    val (body, completion) = sent(CompletionOptions().withServiceTier(ServiceTier.Priority))
    body("service_tier").str shouldBe "auto"
    completion.adjustments.map(_.option) shouldBe List(RequestOption.ServiceTier)
    completion.adjustments.head shouldBe a[RequestAdjustment.Adjusted]
  }

  it should "send no tier for Flex, and report it dropped" in {
    val (body, completion) = sent(CompletionOptions().withServiceTier(ServiceTier.Flex))
    body.obj.keySet should not contain "service_tier"
    completion.adjustments shouldBe List(
      RequestAdjustment.Dropped(RequestOption.ServiceTier, "Anthropic has no flex tier")
    )
  }

  it should "send the tier on a stream too" in {
    exchange(CompletionOptions().withServiceTier(ServiceTier.Default), stream = true)._1
      .body("service_tier")
      .str shouldBe
      "standard_only"
  }

  it should "send Fast as speed with the preview header for Claude Opus 5" in {
    val (request, completion) =
      exchange(CompletionOptions().withServiceTier(ServiceTier.Fast), stream = false, model = "claude-opus-5")
    request.body("speed").str shouldBe "fast"
    request.body.obj.keySet should not contain "service_tier"
    request.betaHeader shouldBe Some("fast-mode-2026-02-01")
    completion.toOption.get.adjustments shouldBe Nil
  }

  it should "preserve configured beta headers when adding the Fast preview" in {
    val opts    = CompletionOptions().withServiceTier(ServiceTier.Fast)
    val beta    = "context-1m-2025-08-07"
    val model   = "claude-opus-5"
    val headers = Map("Anthropic-Beta" -> beta)

    val (complete, _) = exchange(opts, stream = false, model = model, headers = headers)
    complete.betaHeader shouldBe Some(s"$beta,fast-mode-2026-02-01")

    val (stream, _) = exchange(
      opts,
      stream = true,
      response = streamServedAt("standard"),
      contentType = "text/event-stream",
      model = model,
      headers = headers
    )
    stream.betaHeader shouldBe complete.betaHeader
  }

  it should "send Fast on a stream without the preview header for Claude Opus 5.5" in {
    val (request, completion) = exchange(
      CompletionOptions().withServiceTier(ServiceTier.Fast),
      stream = true,
      response = streamServedAt("standard"),
      contentType = "text/event-stream",
      model = "claude-opus-5-5"
    )
    request.body("speed").str shouldBe "fast"
    request.body.obj.keySet should not contain "service_tier"
    request.betaHeader shouldBe None
    completion.map(_.adjustments) shouldBe Right(Nil)
  }

  it should "drop Fast on unavailable and unknown models without sending speed or its beta header" in {
    Seq("claude-sonnet-4-6", "claude-opus-4-6", "claude-opus-5-6", "unknown-claude-model").foreach { model =>
      val (request, completion) =
        exchange(CompletionOptions().withServiceTier(ServiceTier.Fast), stream = false, model = model)
      request.body.obj.keySet should not contain "speed"
      request.body.obj.keySet should not contain "service_tier"
      request.betaHeader shouldBe None
      completion.map(_.adjustments) shouldBe Right(
        List(RequestAdjustment.Dropped(RequestOption.ServiceTier, "This Anthropic model does not support Fast mode"))
      )
    }
  }

  it should "leave Fast off unless it is requested" in {
    val (request, completion) = exchange(CompletionOptions(), stream = false, model = "claude-opus-5")
    request.body.obj.keySet should not contain "speed"
    request.betaHeader shouldBe None
    completion.map(_.adjustments) shouldBe Right(Nil)
  }

  it should "send no tier without one" in {
    sent(CompletionOptions())._1.obj.keySet should not contain "service_tier"
  }

  it should "send ServiceTier.Other as written" in {
    sent(CompletionOptions().withServiceTier(ServiceTier.Other("standard_only")))._1("service_tier").str shouldBe
      "standard_only"
  }

  "estimatedCost" should "use the Fast multiplier for the speed the reply reports" in {
    val fastOptions = CompletionOptions().withServiceTier(ServiceTier.Fast)

    def cost(options: CompletionOptions, speed: String): Option[BigDecimal] =
      exchange(
        options,
        stream = false,
        response = replyServedAt(speed, inputTokens = 1000000, outputTokens = 1000000),
        model = "claude-opus-5-5"
      )._2.toOption.get.estimatedCost

    cost(fastOptions, ""","speed":"fast"""") shouldBe Some(BigDecimal(48))
    cost(fastOptions, ""","speed":"standard"""") shouldBe Some(BigDecimal(24))
    cost(fastOptions, "") shouldBe Some(BigDecimal(24))
    cost(CompletionOptions(), ""","speed":"fast"""") shouldBe Some(BigDecimal(48))
  }

  it should "read reported speed from either usage event in a stream" in {
    val fast = ""","speed":"fast""""
    def cost(start: String, delta: String): Option[BigDecimal] =
      exchange(
        CompletionOptions().withServiceTier(ServiceTier.Fast),
        stream = true,
        response = streamServedAt("standard", start, delta, inputTokens = 1000000, outputTokens = 1000000),
        contentType = "text/event-stream",
        model = "claude-opus-5-5"
      )._2.toOption.get.estimatedCost

    cost(fast, "") shouldBe Some(BigDecimal(48))
    cost("", fast) shouldBe Some(BigDecimal(48))
    cost(fast, ""","speed":"standard"""") shouldBe Some(BigDecimal(24))
    cost("", "") shouldBe Some(BigDecimal(24))
  }

  "servedTier" should "be the tier usage.service_tier names, batch kept as Other, none when it names none (#2746)" in {
    def served(usageTier: String) =
      exchange(CompletionOptions(), stream = false, replyServedAt(usageTier))._2.toOption.get.servedTier
    served(""","service_tier":"standard"""") shouldBe Some(ServiceTier.Default)
    served(""","service_tier":"priority"""") shouldBe Some(ServiceTier.Priority)
    served(""","service_tier":"batch"""") shouldBe Some(ServiceTier.Other("batch"))
    served(""","service_tier":null""") shouldBe None
    served("") shouldBe None
  }

  it should "be read from a stream's message_start" in {
    val (_, completion) =
      exchange(CompletionOptions(), stream = true, streamServedAt("priority"), contentType = "text/event-stream")
    completion.map(c => (c.content, c.servedTier)) shouldBe Right(("ok", Some(ServiceTier.Priority)))
  }
}
