package org.llm4s.imageprocessing.provider

import com.sun.net.httpserver.HttpServer
import org.llm4s.imageprocessing.ImageProcessingClient
import org.llm4s.imageprocessing.config.{ AnthropicVisionConfig, GeminiVisionConfig, OpenAIVisionConfig }
import org.llm4s.imageprocessing.provider.anthropicclient.AnthropicVisionClient
import org.llm4s.imageprocessing.provider.geminiclient.GeminiVisionClient
import org.llm4s.security.Secret
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.awt.image.BufferedImage
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import javax.imageio.ImageIO
import scala.jdk.CollectionConverters._

/** A base URL ending in "/" must not put "//" in the path a vision client posts to. */
@scala.annotation.nowarn("cat=deprecation")
class VisionBaseUrlSpec extends AnyFlatSpec with Matchers {

  /** The paths a local server is asked for while `client`, pointed at `<server><suffix>`, analyses an image. */
  private def requestedPaths(suffix: String)(client: String => ImageProcessingClient): Seq[String] = {
    val seen   = new ConcurrentLinkedQueue[String]()
    val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext(
      "/",
      exchange => {
        seen.add(exchange.getRequestURI.getRawPath)
        exchange.getRequestBody.readAllBytes()
        // only the path matters here, so the reply is an empty object
        val reply = "{}".getBytes("UTF-8")
        exchange.sendResponseHeaders(200, reply.length.toLong)
        exchange.getResponseBody.write(reply)
        exchange.close()
      }
    )
    server.start()

    val image = Files.createTempFile("vision-base-url", ".png")
    try {
      ImageIO.write(new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB), "png", image.toFile) shouldBe true
      client(s"http://127.0.0.1:${server.getAddress.getPort}$suffix").analyzeImage(image.toString)
      seen.asScala.toSeq
    } finally {
      server.stop(0)
      Files.deleteIfExists(image)
      ()
    }
  }

  "OpenAIVisionClient" should "post to a single-slash path when baseUrl ends in \"/\"" in {
    requestedPaths("/v1/") { url =>
      new OpenAIVisionClient(OpenAIVisionConfig(apiKey = Secret("key"), model = "m", baseUrl = url))
    } shouldBe Seq("/v1/chat/completions")
  }

  "AnthropicVisionClient" should "post to a single-slash path when baseUrl ends in \"/\"" in {
    requestedPaths("/") { url =>
      new AnthropicVisionClient(AnthropicVisionConfig(apiKey = Secret("key"), model = "m", baseUrl = url))
    } shouldBe Seq("/v1/messages")
  }

  "GeminiVisionClient" should "post to a single-slash path when baseUrl ends in \"/\"" in {
    requestedPaths("/v1beta/") { url =>
      new GeminiVisionClient(GeminiVisionConfig(apiKey = Secret("key"), model = "m", baseUrl = url))
    } shouldBe Seq("/v1beta/models/m:generateContent")
  }
}
