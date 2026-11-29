package org.llm4s.imageprocessing.provider

import org.llm4s.security.Secret
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import com.sun.net.httpserver.{ HttpExchange, HttpHandler, HttpServer }
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.awt.image.BufferedImage
import java.awt.Color
import javax.imageio.ImageIO
import scala.concurrent.duration.*

import ch.qos.logback.classic.{ Logger => LBLogger }
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender

@scala.annotation.nowarn("cat=deprecation") // the bespoke vision clients are deprecated (#3155)
class VisionClientsSpec extends AnyFunSuite with Matchers {

  // The stub server below responds immediately, so these bound nothing the test is
  // waiting for - they only have to outlast the first HTTP call in a cold JVM. At one
  // second they did not on Windows CI: the call timed out before the stubbed 500
  // arrived, which is still a `Left` but logs nothing to assert on.
  private val RequestTimeout = 30.seconds
  private val ConnectTimeout = 10.seconds

  private def createTestImage(width: Int = 10, height: Int = 10): BufferedImage = {
    val image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
    val g2d   = image.createGraphics()
    g2d.setColor(Color.RED)
    g2d.fillRect(0, 0, width, height)
    g2d.dispose()
    image
  }

  private def withTempImageFile[A](f: String => A): A = {
    val tempFile = Files.createTempFile("test-vision", ".jpg")
    try {
      val testImage = createTestImage()
      ImageIO.write(testImage, "jpg", tempFile.toFile)
      f(tempFile.toString)
    } finally Files.deleteIfExists(tempFile)
  }

  @scala.annotation.nowarn
  private def withTestServer(
    port: Int = 0,
    delayMs: Long = 0L,
    status: Int = 500,
    body: String = "error",
    path: String = "/chat/completions"
  )(f: Int => Unit): Unit = {
    val server = HttpServer.create(new InetSocketAddress(port), 0)
    server.createContext(
      path,
      new HttpHandler {
        override def handle(t: HttpExchange): Unit = {
          if (delayMs > 0) Thread.sleep(delayMs)
          val resp = body.getBytes(StandardCharsets.UTF_8)
          t.getResponseHeaders.add("Content-Type", "application/json")
          t.sendResponseHeaders(status, resp.length)
          val os = t.getResponseBody
          os.write(resp)
          os.close()
        }
      }
    )
    server.setExecutor(Executors.newCachedThreadPool())
    server.start()
    try f(server.getAddress.getPort)
    finally
      server.stop(0)
  }

  test("OpenAIVisionClient: non-200 -> Failure and log body is truncated") {
    val longBody = "E" * 5000
    withTestServer(0, status = 500, body = longBody, path = "/chat/completions") { port =>
      withTempImageFile { imagePath =>
        val cfg = org.llm4s.imageprocessing.config.OpenAIVisionConfig(
          model = "gpt-4o",
          apiKey = Secret("x"),
          baseUrl = s"http://localhost:$port",
          requestTimeout = RequestTimeout,
          connectTimeout = ConnectTimeout
        )
        val client = new org.llm4s.imageprocessing.provider.OpenAIVisionClient(cfg)

        val rootLogger = org.slf4j.LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).asInstanceOf[LBLogger]
        val appender   = new ListAppender[ILoggingEvent]()
        appender.start()
        rootLogger.addAppender(appender)

        // Use the public API instead of reflection
        val result = client.analyzeImage(imagePath, Some("test prompt"))

        // The failure must be the stubbed 500 itself. `isLeft` alone also holds for a
        // timeout or a refused connection, which log nothing and would leave the
        // truncation assertion below failing as a bare `false was not equal to true`.
        val error = result.left.getOrElse(fail(s"expected a failure, got $result")).formatted
        error should include("Status 500")

        // The error body must not be logged in full — the log should contain a truncated marker
        val logged =
          appender.list.toArray.map(_.asInstanceOf[ch.qos.logback.classic.spi.ILoggingEvent].getFormattedMessage)
        logged.exists(_.contains("(truncated, original length:")) shouldBe true

        // Cleanup
        rootLogger.detachAppender(appender)
      }
    }
  }

  test("AnthropicVisionClient: non-200 -> Failure and log body is truncated") {
    val longBody = "E" * 5000
    withTestServer(0, status = 500, body = longBody, path = "/v1/messages") { port =>
      withTempImageFile { imagePath =>
        val cfg = org.llm4s.imageprocessing.config.AnthropicVisionConfig(
          model = "claude-sonnet-4-5",
          apiKey = Secret("x"),
          baseUrl = s"http://localhost:$port",
          requestTimeout = RequestTimeout,
          connectTimeout = ConnectTimeout
        )
        val client = new org.llm4s.imageprocessing.provider.anthropicclient.AnthropicVisionClient(cfg)

        val rootLogger = org.slf4j.LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).asInstanceOf[LBLogger]
        val appender   = new ListAppender[ILoggingEvent]()
        appender.start()
        rootLogger.addAppender(appender)

        // Use the public API instead of reflection
        val result = client.analyzeImage(imagePath, Some("test prompt"))

        // The failure must be the stubbed 500 itself. `isLeft` alone also holds for a
        // timeout or a refused connection, which log nothing and would leave the
        // truncation assertion below failing as a bare `false was not equal to true`.
        val error = result.left.getOrElse(fail(s"expected a failure, got $result")).formatted
        error should include("Status 500")

        // The error body must not be logged in full — the log should contain a truncated marker
        val logged =
          appender.list.toArray.map(_.asInstanceOf[ch.qos.logback.classic.spi.ILoggingEvent].getFormattedMessage)
        logged.exists(_.contains("(truncated, original length:")) shouldBe true

        // Cleanup
        rootLogger.detachAppender(appender)
      }
    }
  }

  /** A local port nothing is listening on, so connecting is refused at once. */
  private def closedPort(): Int = {
    val socket = new java.net.ServerSocket(0)
    val port   = socket.getLocalPort
    socket.close()
    port
  }

  test("OpenAI and Anthropic vision clients send the real key, not its masked form") {
    val seen   = new java.util.concurrent.ConcurrentLinkedQueue[(String, String)]()
    val server = HttpServer.create(new InetSocketAddress(0), 0)
    server.createContext(
      "/",
      new HttpHandler {
        override def handle(t: HttpExchange): Unit = {
          val h = t.getRequestHeaders
          Option(h.getFirst("Authorization")).foreach(v => seen.add("Authorization" -> v))
          Option(h.getFirst("x-api-key")).foreach(v => seen.add("x-api-key" -> v))
          val resp = "error".getBytes(StandardCharsets.UTF_8)
          t.sendResponseHeaders(500, resp.length)
          t.getResponseBody.write(resp)
          t.getResponseBody.close()
        }
      }
    )
    server.start()
    try
      withTempImageFile { imagePath =>
        val url = s"http://localhost:${server.getAddress.getPort}"
        val key = Secret("vision-key-0123456789abcdef")
        new org.llm4s.imageprocessing.provider.OpenAIVisionClient(
          org.llm4s.imageprocessing.config
            .OpenAIVisionConfig(key, "gpt-4o", baseUrl = url, requestTimeout = RequestTimeout)
        ).analyzeImage(imagePath, Some("p")): Unit
        new org.llm4s.imageprocessing.provider.anthropicclient.AnthropicVisionClient(
          org.llm4s.imageprocessing.config
            .AnthropicVisionConfig(key, "claude-sonnet-4-5", baseUrl = url, requestTimeout = RequestTimeout)
        ).analyzeImage(imagePath, Some("p")): Unit
        import scala.jdk.CollectionConverters.*
        (seen.asScala.toSeq should contain).allOf("Authorization" -> s"Bearer ${key.reveal}", "x-api-key" -> key.reveal)
      }
    finally server.stop(0)
  }

  test("OpenAIVisionClient: a refused connection is a Left, never an exception") {
    withTempImageFile { imagePath =>
      val cfg = org.llm4s.imageprocessing.config.OpenAIVisionConfig(
        model = "gpt-4o",
        apiKey = Secret("x"),
        baseUrl = s"http://localhost:${closedPort()}",
        requestTimeout = RequestTimeout,
        connectTimeout = ConnectTimeout
      )
      val error = new org.llm4s.imageprocessing.provider.OpenAIVisionClient(cfg)
        .analyzeImage(imagePath, Some("p"))
        .left
        .getOrElse(fail("expected a failure"))
      error shouldBe a[org.llm4s.error.NetworkError]
    }
  }

  test("OpenAIVisionClient: a blank apiKey is refused before any request, never sent as an empty bearer") {
    withTempImageFile { imagePath =>
      val cfg = org.llm4s.imageprocessing.config.OpenAIVisionConfig(
        model = "gpt-4o",
        apiKey = Secret(" "),
        baseUrl = s"http://localhost:${closedPort()}",
        requestTimeout = RequestTimeout,
        connectTimeout = ConnectTimeout
      )
      val error = new org.llm4s.imageprocessing.provider.OpenAIVisionClient(cfg)
        .analyzeImage(imagePath, Some("p"))
        .left
        .getOrElse(fail("expected a failure"))
      error shouldBe a[org.llm4s.error.ConfigurationError]
      error.message should include("apiKey")
    }
  }

  test("AnthropicVisionClient: a refused connection is a Left, never an exception") {
    withTempImageFile { imagePath =>
      val cfg = org.llm4s.imageprocessing.config.AnthropicVisionConfig(
        model = "claude-sonnet-4-5",
        apiKey = Secret("x"),
        baseUrl = s"http://localhost:${closedPort()}",
        requestTimeout = RequestTimeout,
        connectTimeout = ConnectTimeout
      )
      val error = new org.llm4s.imageprocessing.provider.anthropicclient.AnthropicVisionClient(cfg)
        .analyzeImage(imagePath, Some("p"))
        .left
        .getOrElse(fail("expected a failure"))
      error shouldBe a[org.llm4s.error.NetworkError]
    }
  }

  // ── Replies the vision clients parse ───────────────────────────────

  private def openAI(port: Int) =
    new org.llm4s.imageprocessing.provider.OpenAIVisionClient(
      org.llm4s.imageprocessing.config.OpenAIVisionConfig(
        model = "gpt-4o",
        apiKey = Secret("x"),
        baseUrl = s"http://localhost:$port",
        requestTimeout = RequestTimeout,
        connectTimeout = ConnectTimeout
      )
    )

  private def anthropic(port: Int) =
    new org.llm4s.imageprocessing.provider.anthropicclient.AnthropicVisionClient(
      org.llm4s.imageprocessing.config.AnthropicVisionConfig(
        model = "claude-sonnet-4-5",
        apiKey = Secret("x"),
        baseUrl = s"http://localhost:$port",
        requestTimeout = RequestTimeout,
        connectTimeout = ConnectTimeout
      )
    )

  private val Description = """A person walks a dog past a car on the street. The sign text says "open late"."""

  /** A reply as a model gives it to the OCR prompt: the text itself, with its case and line breaks. */
  private val OcrReply = "OPEN LATE\nFri-Sat until 2am"

  private def openAIReply(text: String, finish: String = "stop"): String =
    ujson
      .Obj(
        "choices" -> ujson.Arr(ujson.Obj("message" -> ujson.Obj("content" -> text), "finish_reason" -> finish)),
        "usage"   -> ujson.Obj("prompt_tokens" -> 120, "completion_tokens" -> 30, "total_tokens" -> 150)
      )
      .render()

  private def anthropicReply(text: String, stop: String = "end_turn"): String =
    ujson
      .Obj(
        "content"     -> ujson.Arr(ujson.Obj("type" -> "text", "text" -> text)),
        "stop_reason" -> stop,
        "usage"       -> ujson.Obj("input_tokens" -> 120, "output_tokens" -> 30)
      )
      .render()

  test("OpenAIVisionClient: a 200 is parsed into description, whole-word tags and objects, and usage") {
    withTestServer(0, status = 200, body = openAIReply(Description), path = "/chat/completions") { port =>
      withTempImageFile { imagePath =>
        val client = openAI(port)
        val result = client.analyzeImage(imagePath, Some("p")).getOrElse(fail("expected a result"))
        result.description shouldBe Description
        result.tags.toSet shouldBe Set("person", "dog", "car", "street")
        result.objects.map(_.label).toSet shouldBe Set("person", "dog", "car")
        result.objects.foreach(o => (o.confidence, o.boundingBox) shouldBe ((None, None)))
        result.confidence shouldBe None
        result.text shouldBe None
        result.usage.map(u => (u.promptTokens, u.completionTokens, u.totalTokens)) shouldBe Some((120, 30, 150))
        client.detectObjects(imagePath).map(_.map(_.label).toSet) shouldBe Right(Set("person", "dog", "car"))
        client.generateTags(imagePath).map(_.contains("dog")) shouldBe Right(true)
      }
    }
  }

  test("OpenAIVisionClient: extractText returns the reply itself (#3148)") {
    withTestServer(0, status = 200, body = openAIReply(OcrReply), path = "/chat/completions") { port =>
      withTempImageFile(imagePath => openAI(port).extractText(imagePath) shouldBe Right(OcrReply))
    }
  }

  test("OpenAIVisionClient: a 200 whose body is not JSON is a failure, not a made-up description") {
    withTestServer(0, status = 200, body = "not json", path = "/chat/completions") { port =>
      withTempImageFile { imagePath =>
        val error = openAI(port).analyzeImage(imagePath, Some("p")).left.getOrElse(fail("expected a failure"))
        error shouldBe a[org.llm4s.error.ServiceError]
      }
    }
  }

  test("OpenAIVisionClient: a refusal, a filtered reply, a cut-off reply and an empty reply are failures (#3147)") {
    val refusal = ujson
      .Obj("choices" -> ujson.Arr(ujson.Obj("message" -> ujson.Obj("content" -> ujson.Null, "refusal" -> "I can't"))))
      .render()
    val cases = Seq(
      refusal                                 -> classOf[org.llm4s.error.ContentFilteredError],
      openAIReply("partly", "content_filter") -> classOf[org.llm4s.error.ContentFilteredError],
      openAIReply("cut", "length")            -> classOf[org.llm4s.error.ProcessingError],
      openAIReply("")                         -> classOf[org.llm4s.error.ServiceError]
    )
    cases.foreach { case (body, expected) =>
      withTestServer(0, status = 200, body = body, path = "/chat/completions") { port =>
        withTempImageFile { imagePath =>
          val error = openAI(port).analyzeImage(imagePath, Some("p")).left.getOrElse(fail(s"expected a failure: $body"))
          withClue(body)(expected.isInstance(error) shouldBe true)
        }
      }
    }
  }

  test("OpenAIVisionClient: a blank model is refused before any request (#3147)") {
    withTempImageFile { imagePath =>
      val client = new org.llm4s.imageprocessing.provider.OpenAIVisionClient(
        org.llm4s.imageprocessing.config.OpenAIVisionConfig(Secret("k"), " ", baseUrl = "http://127.0.0.1:1")
      )
      client.analyzeImage(imagePath).left.toOption.get shouldBe a[org.llm4s.error.ConfigurationError]
    }
  }

  test("OpenAIVisionClient: a 200 without choices is a failure, not an exception") {
    withTestServer(0, status = 200, body = """{"unexpected":true}""", path = "/chat/completions") { port =>
      withTempImageFile { imagePath =>
        val error = openAI(port).analyzeImage(imagePath, Some("p")).left.getOrElse(fail("expected a failure"))
        error.formatted should include("choices")
      }
    }
  }

  test("OpenAIVisionClient: an error reply's code, type or message is reported") {
    val cases = Seq(
      """{"error":{"message":"bad image","code":"invalid_image"}}"""         -> "invalid_image: bad image",
      """{"error":{"message":"bad image","type":"invalid_request_error"}}""" -> "invalid_request_error: bad image",
      """{"error":{"message":"bad image"}}"""                                -> "Status 400: bad image",
      """not json"""                                                         -> "Status 400: not json"
    )
    cases.foreach { case (body, expected) =>
      withTestServer(0, status = 400, body = body, path = "/chat/completions") { port =>
        withTempImageFile { imagePath =>
          val error = openAI(port).analyzeImage(imagePath, Some("p")).left.getOrElse(fail("expected a failure"))
          withClue(body)(error.formatted should include(expected))
        }
      }
    }
  }

  test("AnthropicVisionClient: a 200 is parsed into description, whole-word tags and objects, and usage") {
    withTestServer(0, status = 200, body = anthropicReply(Description), path = "/v1/messages") { port =>
      withTempImageFile { imagePath =>
        val client = anthropic(port)
        val result = client.analyzeImage(imagePath, Some("p")).getOrElse(fail("expected a result"))
        result.description shouldBe Description
        result.tags.toSet shouldBe Set("person", "dog", "car", "street")
        result.objects.map(_.label).toSet shouldBe Set("person", "dog", "car")
        result.text shouldBe None
        result.usage.map(u => (u.promptTokens, u.completionTokens, u.totalTokens)) shouldBe Some((120, 30, 150))
        client.detectObjects(imagePath).map(_.map(_.label).toSet) shouldBe Right(Set("person", "dog", "car"))
        client.generateTags(imagePath).map(_.contains("dog")) shouldBe Right(true)
      }
    }
  }

  test("AnthropicVisionClient: extractText returns the reply itself, every text block joined (#3148)") {
    val reply = ujson
      .Obj(
        "content" -> ujson.Arr(
          ujson.Obj("type" -> "text", "text" -> "OPEN LATE\n"),
          ujson.Obj("type" -> "text", "text" -> "Fri-Sat until 2am")
        ),
        "stop_reason" -> "end_turn"
      )
      .render()
    withTestServer(0, status = 200, body = reply, path = "/v1/messages") { port =>
      withTempImageFile(imagePath => anthropic(port).extractText(imagePath) shouldBe Right(OcrReply))
    }
  }

  test("AnthropicVisionClient: a 200 whose body is not JSON is a failure, not a made-up description") {
    withTestServer(0, status = 200, body = "not json", path = "/v1/messages") { port =>
      withTempImageFile { imagePath =>
        val error = anthropic(port).analyzeImage(imagePath, Some("p")).left.getOrElse(fail("expected a failure"))
        error shouldBe a[org.llm4s.error.ServiceError]
      }
    }
  }

  test("AnthropicVisionClient: a refusal, a cut-off reply and empty content are failures (#3147)") {
    val cases = Seq(
      anthropicReply("", "refusal")       -> classOf[org.llm4s.error.ContentFilteredError],
      anthropicReply("cut", "max_tokens") -> classOf[org.llm4s.error.ProcessingError],
      ujson.Obj("content" -> ujson.Arr(), "stop_reason" -> "end_turn").render() -> classOf[org.llm4s.error.ServiceError]
    )
    cases.foreach { case (body, expected) =>
      withTestServer(0, status = 200, body = body, path = "/v1/messages") { port =>
        withTempImageFile { imagePath =>
          val error =
            anthropic(port).analyzeImage(imagePath, Some("p")).left.getOrElse(fail(s"expected a failure: $body"))
          withClue(body)(expected.isInstance(error) shouldBe true)
        }
      }
    }
  }

  test("AnthropicVisionClient: a blank API key is refused before any request, never sent as an empty x-api-key") {
    withTempImageFile { imagePath =>
      val client = new org.llm4s.imageprocessing.provider.anthropicclient.AnthropicVisionClient(
        org.llm4s.imageprocessing.config.AnthropicVisionConfig(Secret(" "), "claude-sonnet-4-5", "http://127.0.0.1:1")
      )
      val error = client.analyzeImage(imagePath).left.toOption.get
      error shouldBe a[org.llm4s.error.ConfigurationError]
      error.message should include("API key")
    }
  }

  test(
    "Vision clients send the media type of the bytes, the limit they are configured with, and max_completion_tokens"
  ) {
    val bodies = new java.util.concurrent.ConcurrentLinkedQueue[String]()
    val server = HttpServer.create(new InetSocketAddress(0), 0)
    def answer(reply: String): HttpHandler = (t: HttpExchange) => {
      bodies.add(new String(t.getRequestBody.readAllBytes(), StandardCharsets.UTF_8))
      val resp = reply.getBytes(StandardCharsets.UTF_8)
      t.sendResponseHeaders(200, resp.length)
      t.getResponseBody.write(resp)
      t.close()
    }
    server.createContext("/chat/completions", answer(openAIReply("ok")))
    server.createContext("/v1/messages", answer(anthropicReply("ok")))
    server.start()
    val jpegNamedPng = Files.createTempFile("test-vision", ".png")
    try {
      ImageIO.write(createTestImage(), "jpg", jpegNamedPng.toFile) shouldBe true
      val url = s"http://localhost:${server.getAddress.getPort}"
      new org.llm4s.imageprocessing.provider.OpenAIVisionClient(
        org.llm4s.imageprocessing.config.OpenAIVisionConfig(Secret("k"), "gpt-4o", url, maxOutputTokens = 77)
      ).analyzeImage(jpegNamedPng.toString).isRight shouldBe true
      new org.llm4s.imageprocessing.provider.anthropicclient.AnthropicVisionClient(
        org.llm4s.imageprocessing.config
          .AnthropicVisionConfig(Secret("k"), "claude-sonnet-4-5", url, maxOutputTokens = 88)
      ).analyzeImage(jpegNamedPng.toString).isRight shouldBe true

      val Seq(openAIBody, anthropicBody) = bodies.toArray.toSeq.map(b => ujson.read(b.toString)): @unchecked
      openAIBody("max_completion_tokens").num shouldBe 77
      openAIBody.obj.contains("max_tokens") shouldBe false
      openAIBody("messages")(0)("content")(1)("image_url")("url").str should startWith("data:image/jpeg;base64,")
      anthropicBody("max_tokens").num shouldBe 88
      anthropicBody("messages")(0)("content")(1)("source")("media_type").str shouldBe "image/jpeg"
    } finally {
      server.stop(0)
      Files.deleteIfExists(jpegNamedPng)
    }
  }

  test("AnthropicVisionClient: a 200 without content is a failure, not an exception") {
    withTestServer(0, status = 200, body = """{"unexpected":true}""", path = "/v1/messages") { port =>
      withTempImageFile { imagePath =>
        val error = anthropic(port).analyzeImage(imagePath, Some("p")).left.getOrElse(fail("expected a failure"))
        error.formatted should include("content")
      }
    }
  }

  test("AnthropicVisionClient: an error reply's type or message is reported") {
    val cases = Seq(
      """{"error":{"type":"invalid_request_error","message":"bad image"}}""" -> "invalid_request_error: bad image",
      """{"error":{"message":"bad image"}}"""                                -> "Status 400: bad image",
      """not json"""                                                         -> "Status 400: not json"
    )
    cases.foreach { case (body, expected) =>
      withTestServer(0, status = 400, body = body, path = "/v1/messages") { port =>
        withTempImageFile { imagePath =>
          val error = anthropic(port).analyzeImage(imagePath, Some("p")).left.getOrElse(fail("expected a failure"))
          withClue(body)(error.formatted should include(expected))
        }
      }
    }
  }
}
