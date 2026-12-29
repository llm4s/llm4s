package org.llm4s.llmconnect.provider

import org.llm4s.config.BedrockConfigKeys.*
import org.llm4s.error.*
import org.llm4s.http.{ HttpNetworkSettings, HttpProxy }
import org.llm4s.llmconnect.config.{ EmbeddingModelConfig, EmbeddingProviderConfig, ProviderTimeouts }
import org.llm4s.llmconnect.model.{ EmbeddingRequest, EmbeddingResponse, EmbeddingUsage, InputPurpose }
import org.llm4s.llmconnect.provider.BedrockTestSupport.errorBody
import org.llm4s.testkit.LocalProviderTestServer.{ holdOpen, sendJsonResponse, withServer }
import org.llm4s.testkit.ProviderModuleChecks
import org.llm4s.testutil.RecordingProxy
import org.llm4s.types.ProviderModelTypes.{ BaseUrl, ModelName, ProviderId }
import org.llm4s.types.Result
import com.sun.net.httpserver.HttpExchange
import org.scalatest.{ EitherValues, OptionValues }
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Using

/**
 * Titan Text Embeddings V2 and Cohere Embed on Bedrock against a local server (#4498), through the AWS SDK: what each
 * request holds, how many texts go in one call, how an answer is read, and what an error becomes. No AWS account.
 */
final class BedrockEmbeddingProviderSpec
    extends AnyWordSpec
    with Matchers
    with EitherValues
    with OptionValues
    with ProviderModuleChecks {

  private val Titan      = "amazon.titan-embed-text-v2:0"
  private val CohereV3   = "cohere.embed-english-v3"
  private val CohereV4   = "cohere.embed-v4:0"
  private val TokenCount = "x-amzn-bedrock-input-token-count"

  /** One request as the server saw it. */
  final private case class Sent(path: String, body: ujson.Value, authorization: String)

  private def config(url: String, model: String, extras: (String, String)*): EmbeddingProviderConfig =
    EmbeddingProviderConfig(
      ProviderId("bedrock"),
      BaseUrl(url),
      ModelName(model),
      extras =
        Map(REGION_KEY -> "eu-west-1", ACCESS_KEY_ID_KEY -> "AKIDEXAMPLE", SECRET_ACCESS_KEY_KEY -> "secret-value")
          ++ extras
    )

  private def provider(config: EmbeddingProviderConfig): EmbeddingProvider =
    BedrockEmbeddingProvider.fromConfig(config).value

  private def request(model: String, texts: Seq[String], purpose: InputPurpose = InputPurpose.Document) =
    EmbeddingRequest(texts, EmbeddingModelConfig(ModelName(model), 1024), purpose)

  /** Embeds `texts` against a server that answers with `answer`, and returns the result with every request sent. */
  private def embed(
    model: String,
    texts: Seq[String],
    purpose: InputPurpose = InputPurpose.Document,
    extras: Seq[(String, String)] = Nil
  )(answer: (HttpExchange, ujson.Value) => Unit): (Result[EmbeddingResponse], Seq[Sent]) = {
    val sent   = new ConcurrentLinkedQueue[Sent]
    var result = Option.empty[Result[EmbeddingResponse]]
    withServer("/") { exchange =>
      val body = ujson.read(new String(exchange.getRequestBody.readAllBytes(), UTF_8))
      sent.add(Sent(exchange.getRequestURI.getPath, body, exchange.getRequestHeaders.getFirst("Authorization"))): Unit
      answer(exchange, body)
    }(url => result = Some(provider(config(url, model, extras*)).embed(request(model, texts, purpose))))
    (result.value, sent.asScala.toSeq)
  }

  /** Titan's answer: a vector that says which text it is for, and a token count. */
  private def titan(exchange: HttpExchange, body: ujson.Value): Unit = {
    val text = body("inputText").str
    sendJsonResponse(
      exchange,
      200,
      ujson.Obj("embedding" -> Seq(text.length.toDouble, 0.5), "inputTextTokenCount" -> text.length).render()
    )
  }

  /** An answer of Titan with a vector of `size` numbers. */
  private def titanOf(size: Int)(exchange: HttpExchange, @annotation.unused body: ujson.Value): Unit =
    sendJsonResponse(exchange, 200, ujson.Obj("embedding" -> Seq.fill(size)(0.5)).render())

  private def lengths(body: ujson.Value): Seq[Seq[Double]] =
    body("texts").arr.map(t => Seq(t.str.length.toDouble)).toSeq

  /** Cohere's answer by type, with Bedrock's token count header. */
  private def cohere(exchange: HttpExchange, body: ujson.Value): Unit = {
    exchange.getResponseHeaders.add(TokenCount, (body("texts").arr.size * 3).toString)
    sendJsonResponse(
      exchange,
      200,
      ujson.Obj("embeddings" -> ujson.Obj("float" -> lengths(body)), "response_type" -> "embeddings_by_type").render()
    )
  }

  "Titan Text Embeddings V2" should {

    "send one text per call, in order, and add up the tokens" in {
      val (result, sent) = embed(Titan, Seq("a", "bbb", "cc"))(titan)
      result.value.embeddings shouldBe Seq(Seq(1.0, 0.5), Seq(3.0, 0.5), Seq(2.0, 0.5))
      result.value.usage.value shouldBe EmbeddingUsage(promptTokens = 6, totalTokens = 6)
      result.value.metadata shouldBe Map("provider" -> "bedrock", "model" -> Titan, "count" -> "3")
      sent.map(_.path).distinct shouldBe Seq(s"/model/$Titan/invoke")
      sent.map(_.body) shouldBe Seq("a", "bbb", "cc").map(text => ujson.Obj("inputText" -> text))
    }

    "sign the call with the section's credentials for its region" in {
      val (_, sent) = embed(Titan, Seq("a"))(titan)
      sent.head.authorization should startWith("AWS4-HMAC-SHA256 Credential=AKIDEXAMPLE/")
      sent.head.authorization should include("/eu-west-1/bedrock/aws4_request")
    }

    "send dimensions and normalize when the section sets them" in {
      val (result, sent) =
        embed(Titan, Seq("a"), extras = Seq(DIMENSIONS_KEY -> "256", NORMALIZE_KEY -> "false"))(titanOf(256))
      sent.head.body shouldBe ujson.Obj("inputText" -> "a", "dimensions" -> 256, "normalize" -> false)
      result.value.embeddings.map(_.size) shouldBe Seq(256)
    }

    "refuse a vector of another size than the dimensions the section sets" in
      Seq(0, 2, 1024).foreach { size =>
        val (result, _) = embed(Titan, Seq("a"), extras = Seq(DIMENSIONS_KEY -> "256"))(titanOf(size))
        result.left.value shouldBe a[EmbeddingError]
        result.left.value.message should include(s"expected vectors of 256 numbers but received one of $size")
      }

    "embed a query as it embeds a document" in {
      val (_, sent) = embed(Titan, Seq("a"), InputPurpose.Query)(titan)
      sent.head.body shouldBe ujson.Obj("inputText" -> "a")
    }

    "stop at the first call that fails" in {
      val (result, sent) = embed(Titan, Seq("a", "bb", "ccc")) { (exchange, body) =>
        if (body("inputText").str == "bb")
          sendJsonResponse(exchange, 500, errorBody("InternalServerException", "boom"))
        else titan(exchange, body)
      }
      result.left.value shouldBe a[ServiceError]
      sent should have size 2
    }

    "report no usage rather than a part of it when an answer has no token count" in {
      val (result, _) = embed(Titan, Seq("a", "bb")) { (exchange, body) =>
        if (body("inputText").str == "bb") sendJsonResponse(exchange, 200, """{"embedding":[1.0]}""")
        else titan(exchange, body)
      }
      result.value.embeddings should have size 2
      result.value.usage shouldBe None
    }
  }

  "Cohere Embed" should {

    "send up to 96 texts per call and keep their order" in {
      val texts          = (1 to 200).map("x" * _)
      val (result, sent) = embed(CohereV3, texts)(cohere)
      sent.map(_.body("texts").arr.size) shouldBe Seq(96, 96, 8)
      result.value.embeddings shouldBe texts.map(text => Seq(text.length.toDouble))
      result.value.usage.value.totalTokens shouldBe 600
    }

    "say whether the texts are documents or a query, and ask for float vectors" in {
      val (_, documents) = embed(CohereV3, Seq("a"))(cohere)
      val (_, query)     = embed(CohereV3, Seq("a"), InputPurpose.Query)(cohere)
      documents.head.path shouldBe s"/model/$CohereV3/invoke"
      documents.head.body shouldBe
        ujson.Obj("texts" -> Seq("a"), "input_type" -> "search_document", "embedding_types" -> Seq("float"))
      query.head.body("input_type").str shouldBe "search_query"
    }

    "send dimensions to v4 as output_dimension, through an inference profile too" in
      Seq(CohereV4, s"us.$CohereV4").foreach { model =>
        val (_, sent) = embed(model, Seq("a"), extras = Seq(DIMENSIONS_KEY -> "512"))(cohere)
        sent.head.path shouldBe s"/model/$model/invoke"
        sent.head.body("output_dimension").num shouldBe 512
      }

    "read vectors that are not keyed by type, and report no usage without the token count header" in {
      val (result, _) = embed(CohereV3, Seq("a", "bb")) { (exchange, body) =>
        sendJsonResponse(exchange, 200, ujson.Obj("embeddings" -> lengths(body)).render())
      }
      result.value.embeddings shouldBe Seq(Seq(1.0), Seq(2.0))
      result.value.usage shouldBe None
    }

    "refuse an answer with fewer vectors than texts" in {
      val (result, _) = embed(CohereV3, Seq("a", "bb")) { (exchange, _) =>
        sendJsonResponse(exchange, 200, """{"embeddings":{"float":[[1.0]]}}""")
      }
      result.left.value shouldBe a[EmbeddingError]
      result.left.value.message should include("expected 2 vectors but received 1")
    }
  }

  "The Bedrock embedding provider" should {

    "send nothing for no texts" in
      Seq(Titan, CohereV3).foreach { model =>
        val (result, sent) = embed(model, Nil)(titan)
        result.value.embeddings shouldBe empty
        result.value.usage shouldBe None
        sent shouldBe empty
      }

    "report an answer it cannot read, without a word of the texts" in
      Seq("{}", "not json", """{"embedding":"x"}""").foreach { body =>
        val (result, _) = embed(Titan, Seq("my private text"))((exchange, _) => sendJsonResponse(exchange, 200, body))
        result.left.value shouldBe a[EmbeddingError]
        result.left.value.message should include(Titan)
        (result.left.value.message should not).include("private")
      }

    "map the service's errors as the chat client does, one request each" in {
      val expected = Seq(
        (429, "ThrottlingException", "RateLimitError", true),
        (403, "AccessDeniedException", "AuthenticationError", false),
        (400, "ValidationException", "ValidationError", false),
        (404, "ResourceNotFoundException", "ModelNotFoundError", false),
        (503, "ServiceUnavailableException", "ServiceError", true)
      )
      expected.foreach { case (status, errorType, name, retryable) =>
        val (result, sent) = embed(Titan, Seq("a")) { (exchange, _) =>
          sendJsonResponse(exchange, status, errorBody(errorType, "boom"))
        }
        val error = result.left.value
        withClue(errorType)(
          (error.getClass.getSimpleName, error.isRetryable, sent.size) shouldBe ((name, retryable, 1))
        )
      }
    }

    "report a call that takes longer than timeouts.request as a TimeoutError" in
      withServer("/")(holdOpen) { url =>
        val limited = config(url, Titan).withTimeouts(ProviderTimeouts(Some(300.millis)))
        val error   = provider(limited).embed(request(Titan, Seq("a"))).left.value
        error shouldBe a[TimeoutError]
        error.asInstanceOf[TimeoutError].operation shouldBe "bedrock.embed"
        error.asInstanceOf[TimeoutError].timeoutDuration shouldBe 300.millis
      }

    "return CancelledError when its thread is interrupted during a call" in
      withServer("/")(holdOpen) { url =>
        val built = provider(config(url, Titan))
        assertCallCancelsWhenInterrupted("embed")(built.embed(request(Titan, Seq("a"))))
      }

    "go through the proxy of llm4s.http" in
      Using.resource(RecordingProxy.start(body = """{"embedding":[1.0],"inputTextTokenCount":1}""")) { proxy =>
        val settings = HttpNetworkSettings(proxy = Some(HttpProxy("127.0.0.1", proxy.port).withNonProxyHosts(Nil)))
        val proxied  = config("http://bedrock.aws.test", Titan).withNetwork(settings)
        provider(proxied).embed(request(Titan, Seq("a"))).value.embeddings shouldBe Seq(Seq(1.0))
        proxy.requests.map(_.target) should have size 1
        proxy.requests.head.target should startWith("http://bedrock.aws.test/model/")
      }
  }

  "The settings of a Bedrock embedding provider" should {

    def refused(model: String, extras: (String, String)*): String = {
      val error = BedrockEmbeddingProvider.fromConfig(config("http://localhost:1", model, extras*)).left.value
      error shouldBe a[ConfigurationError]
      error.message
    }

    "refuse a model it does not know, naming the ones it knows" in {
      val message = refused("amazon.titan-embed-image-v1")
      message should include("amazon.titan-embed-image-v1")
      message should include(Titan)
      message should include(CohereV4)
    }

    "refuse dimensions the model does not offer" in {
      refused(Titan, DIMENSIONS_KEY -> "1536") should include("one of 256, 512, 1024")
      refused(CohereV4, DIMENSIONS_KEY -> "300") should include("one of 256, 512, 1024, 1536")
      refused(CohereV3, DIMENSIONS_KEY -> "1024") should include("one size")
      refused(Titan, DIMENSIONS_KEY -> "many") should include("dimensions must be a whole number")
    }

    "refuse normalize for a model without it, and a value that is not a boolean" in {
      refused(CohereV4, NORMALIZE_KEY -> "true") should include("normalize")
      refused(Titan, NORMALIZE_KEY -> "yes") should include("normalize must be true or false")
    }

    "refuse a missing region, half a key pair, and credentials beside a profile" in {
      refused(Titan, REGION_KEY -> " ") should include("llm4s.embeddings.bedrock.region")
      val halfPair = config("http://localhost:1", Titan)
        .withExtras(Map(REGION_KEY -> "eu-west-1", ACCESS_KEY_ID_KEY -> "AKIDEXAMPLE"))
      BedrockEmbeddingProvider.fromConfig(halfPair).left.value.message should include("together")
      refused(Titan, PROFILE_KEY -> "work") should include("not both")
    }

    "be checked against the model of each request" in {
      val built = provider(config("http://localhost:1", Titan, DIMENSIONS_KEY -> "1024"))
      built.embed(request(CohereV3, Seq("a"))).left.value shouldBe a[ConfigurationError]
    }
  }
}
