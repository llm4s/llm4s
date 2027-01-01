package org.llm4s.llmconnect.provider

import org.llm4s.error.{
  AuthenticationError,
  CancelledError,
  ConfigurationError,
  EmbeddingError,
  ModelNotFoundError,
  NetworkError,
  RateLimitError,
  ServiceError,
  TimeoutError,
  ValidationError
}
import org.llm4s.http.{ HttpBody, HttpMethod, HttpRequest, HttpResponse, Llm4sHttpClient, StreamingHttpResponse }
import org.llm4s.llmconnect.config.{ EmbeddingModelConfig, EmbeddingProviderConfig }
import org.llm4s.llmconnect.model.{ EmbeddingRequest, EmbeddingUsage, InputPurpose }
import org.llm4s.llmconnect.spi.{ EmbeddingBuildContext, EmbeddingConfigContext, EmbeddingProviderSection }
import org.llm4s.security.Secret
import org.llm4s.testkit.LocalProviderTestServer
import org.llm4s.testutil.EchoedCredentials
import org.llm4s.types.ProviderModelTypes.{ BaseUrl, ModelName, ProviderId }
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import ujson.read

import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.{ AtomicInteger, AtomicReference }
import scala.collection.mutable
import scala.concurrent.duration.*

/**
 * `VertexAIEmbeddingProvider` against Vertex AI's `:predict` text-embeddings contract:
 * endpoint shape, OAuth2 Bearer auth (and 401 refresh retry), `instances` with `content` and
 * `task_type`, optional `parameters.outputDimensionality`, response vector order, usage from
 * `predictions[].embeddings.statistics.token_count`, batching (250 for `text-embedding-005`, 1 for
 * `gemini-embedding-001`), HTTP error mapping (including 429 with `Retry-After` and
 * `google.rpc.RetryInfo`), secret redaction, and real local HTTP wire checks (no Google calls).
 */
class VertexAIEmbeddingProviderSpec extends AnyFlatSpec with Matchers {

  private val projectId    = "my-gcp-project"
  private val location     = "us-central1"
  private val testToken    = "ya29.vertex-SECRET-token-123"
  private val refreshedTok = "ya29.vertex-FRESH-token-456"
  private val modelCfg005  = EmbeddingModelConfig(ModelName("text-embedding-005"), 768)
  private val modelCfgGem  = EmbeddingModelConfig(ModelName("gemini-embedding-001"), 3072)

  private def cfg(
    base: String = s"https://$location-aiplatform.googleapis.com/v1",
    model: String = "text-embedding-005",
    loc: String = location,
    outputDim: Option[Int] = None,
    apiKey: Option[String] = None
  ): EmbeddingProviderConfig = {
    val extras =
      Map(VertexAIEmbeddingProvider.ProjectKey -> projectId, VertexAIEmbeddingProvider.LocationKey -> loc) ++
        outputDim.map(d => VertexAIEmbeddingProvider.OutputDimensionalityKey -> d.toString)
    EmbeddingProviderConfig(
      providerId = ProviderId("vertexai"),
      baseUrl = BaseUrl(base),
      model = ModelName(model),
      apiKey = apiKey.map(Secret(_)),
      extras = extras
    )
  }

  /** Builds a Vertex AI `:predict` JSON response with optional per-prediction `token_count`. */
  private def predictBody(
    vectors: Seq[Seq[Double]],
    tokenCounts: Seq[Option[Int]],
    billableChars: Option[Int] = None
  ): String = {
    val preds = vectors.zipWithIndex
      .map { case (vec, i) =>
        val vals = vec.mkString("[", ",", "]")
        val stats = tokenCounts.lift(i).flatten match {
          case Some(tc) => s""","statistics":{"truncated":false,"token_count":$tc}"""
          case None     => ""
        }
        s"""{"embeddings":{"values":$vals$stats}}"""
      }
      .mkString("[", ",", "]")
    val meta = billableChars.map(c => s""","metadata":{"billableCharacterCount":$c}""").getOrElse("")
    s"""{"predictions":$preds$meta}"""
  }

  private def ok(
    vectors: Seq[Seq[Double]],
    tokenCounts: Seq[Option[Int]] = Seq.empty,
    billableChars: Option[Int] = None
  ): HttpResponse =
    HttpResponse(200, predictBody(vectors, tokenCounts, billableChars), Map.empty)

  private def vectorsFor(texts: Seq[String]): Seq[Seq[Double]] = texts.map(t => Seq(t.drop(1).toDouble))

  private def envWith(token: String): String => Option[String] = {
    case "GOOGLE_ACCESS_TOKEN" => Some(token)
    case _                     => None
  }

  /** Records every POST request to `:predict` and answers via `respond(index, texts)`. */
  private class RecordingHttp(respond: (Int, Seq[String]) => HttpResponse) extends Llm4sHttpClient {
    val requests: mutable.Buffer[(String, Map[String, String], String, FiniteDuration)] = mutable.Buffer.empty
    def textsOf(i: Int): Seq[String] = read(requests(i)._3)("instances").arr.map(_("content").str).toSeq

    override def send(request: HttpRequest): Result[StreamingHttpResponse] =
      request.method match {
        case HttpMethod.Post =>
          val text = request.body match {
            case HttpBody.Text(t) => t
            case _                => ""
          }
          requests += ((request.url, request.headers, text, request.responseTimeout))
          val idx = requests.size - 1
          Right(respond(idx, textsOf(idx)).toStreaming)
        case _ =>
          Left(NetworkError("unexpected method", None, request.url))
      }
  }

  /** Answers the nth POST with `script(n)`. */
  private class ScriptedPost(script: Int => Result[HttpResponse]) extends Llm4sHttpClient {
    val calls = new AtomicInteger(0)

    override def send(request: HttpRequest): Result[StreamingHttpResponse] =
      request.method match {
        case HttpMethod.Post => script(calls.getAndIncrement()).map(_.toStreaming)
        case _               => Left(NetworkError("unexpected method", None, request.url))
      }
  }

  private def providerFor(
    http: Llm4sHttpClient,
    config: EmbeddingProviderConfig = cfg(),
    taskType: Option[VertexAITaskType] = None,
    env: String => Option[String] = envWith(testToken)
  ): EmbeddingProvider =
    VertexAIEmbeddingProvider
      .forTest(config, http, taskType, envReader = env)
      .fold(err => fail(s"unexpected provider build failure: $err"), identity)

  "the request" should "hit the regional :predict endpoint with Bearer token and JSON content type" in {
    val http = new RecordingHttp((_, sent) => ok(vectorsFor(sent.indices.map(i => s"t$i"))))
    val p = providerFor(
      http,
      cfg(base = VertexAIEmbeddingProvider.computedBaseUrl("europe-west4"), loc = "europe-west4")
    )

    val res = p.embed(EmbeddingRequest(Seq("hello"), modelCfg005))
    res.isRight shouldBe true

    http.requests.size shouldBe 1
    val (url, headers, body, timeout) = http.requests.head
    url shouldBe s"https://europe-west4-aiplatform.googleapis.com/v1/projects/$projectId/locations/europe-west4/publishers/google/models/text-embedding-005:predict"
    headers.get("Authorization") shouldBe Some(s"Bearer $testToken")
    headers.get("Content-Type") shouldBe Some("application/json")
    timeout shouldBe 120.seconds

    val sent = read(body)
    sent("instances").arr.toSeq shouldBe Seq(ujson.Obj("content" -> "hello", "task_type" -> "RETRIEVAL_DOCUMENT"))
    sent.obj.contains("parameters") shouldBe false
  }

  it should "use the global endpoint host when location is global" in {
    val base = VertexAIEmbeddingProvider.computedBaseUrl("global")
    base shouldBe "https://aiplatform.googleapis.com/v1"

    val http = new RecordingHttp((_, _) => ok(Seq(Seq(0.5))))
    providerFor(http, cfg(base = base, loc = "global")).embed(EmbeddingRequest(Seq("hi"), modelCfg005))
    http.requests.head._1 shouldBe s"https://aiplatform.googleapis.com/v1/projects/$projectId/locations/global/publishers/google/models/text-embedding-005:predict"
  }

  it should "map InputPurpose.Document and InputPurpose.Query to RETRIEVAL_DOCUMENT and RETRIEVAL_QUERY" in {
    val http = new RecordingHttp((_, _) => ok(Seq(Seq(0.1))))
    val p    = providerFor(http)

    p.embed(EmbeddingRequest(Seq("doc"), modelCfg005, InputPurpose.Document))
    read(http.requests.last._3)("instances")(0)("task_type").str shouldBe "RETRIEVAL_DOCUMENT"

    p.embed(EmbeddingRequest(Seq("query"), modelCfg005, InputPurpose.Query))
    read(http.requests.last._3)("instances")(0)("task_type").str shouldBe "RETRIEVAL_QUERY"
  }

  it should "send every supported VertexAITaskType wire name and let an explicit task override InputPurpose" in {
    val expected = Map(
      VertexAITaskType.RetrievalDocument  -> "RETRIEVAL_DOCUMENT",
      VertexAITaskType.RetrievalQuery     -> "RETRIEVAL_QUERY",
      VertexAITaskType.SemanticSimilarity -> "SEMANTIC_SIMILARITY",
      VertexAITaskType.Classification     -> "CLASSIFICATION",
      VertexAITaskType.Clustering         -> "CLUSTERING",
      VertexAITaskType.QuestionAnswering  -> "QUESTION_ANSWERING",
      VertexAITaskType.FactVerification   -> "FACT_VERIFICATION",
      VertexAITaskType.CodeRetrievalQuery -> "CODE_RETRIEVAL_QUERY"
    )
    expected.size shouldBe VertexAITaskType.values.length
    VertexAITaskType.values.foreach { tt =>
      val http = new RecordingHttp((_, _) => ok(Seq(Seq(1.0))))
      providerFor(http, taskType = Some(tt)).embed(EmbeddingRequest(Seq("a"), modelCfg005, InputPurpose.Query))
      withClue(tt.toString) {
        read(http.requests.head._3)("instances")(0)("task_type").str shouldBe expected(tt)
      }
    }
  }

  it should "include parameters.outputDimensionality only when configured" in {
    val http = new RecordingHttp((_, _) => ok(Seq(Seq(0.1, 0.2))))
    providerFor(http, cfg(outputDim = Some(256))).embed(EmbeddingRequest(Seq("hi"), modelCfg005))
    read(http.requests.head._3)("parameters") shouldBe ujson.Obj("outputDimensionality" -> 256)
  }

  "the response" should "parse predictions.embeddings.values in input order with full precision" in {
    val raw =
      """{"predictions":[
        |  {"embeddings":{"values":[1,-2,0.123456789012345,1e-7],"statistics":{"truncated":false,"token_count":3}}},
        |  {"embeddings":{"values":[3.5,4,5,6],"statistics":{"truncated":false,"token_count":5}}}
        |]}""".stripMargin
    val http = new RecordingHttp((_, _) => HttpResponse(200, raw, Map.empty))
    val res  = providerFor(http).embed(EmbeddingRequest(Seq("a", "b"), modelCfg005)).toOption.get

    res.embeddings shouldBe Seq(Vector(1.0, -2.0, 0.123456789012345, 1e-7), Vector(3.5, 4.0, 5.0, 6.0))
    res.usage shouldBe Some(EmbeddingUsage(promptTokens = 8, totalTokens = 8))
    res.metadata shouldBe Map(
      "provider"  -> "vertexai",
      "model"     -> "text-embedding-005",
      "count"     -> "2",
      "task_type" -> "RETRIEVAL_DOCUMENT",
      "location"  -> location
    )
  }

  it should "record usage only when every prediction reports statistics.token_count, never from billableCharacterCount" in {
    val partial = new RecordingHttp((_, _) => ok(Seq(Seq(0.1), Seq(0.2)), Seq(Some(4), None), billableChars = Some(20)))
    providerFor(partial).embed(EmbeddingRequest(Seq("a", "b"), modelCfg005)).toOption.get.usage shouldBe None

    val charsOnly = new RecordingHttp((_, _) => ok(Seq(Seq(0.1)), Seq.empty, billableChars = Some(12)))
    providerFor(charsOnly).embed(EmbeddingRequest(Seq("a"), modelCfg005)).toOption.get.usage shouldBe None
  }

  it should "log a warning without logging the text when statistics.truncated is true" in {
    val secretInput = "SENSITIVE-LONG-TEXT-DO-NOT-LOG"
    val raw =
      """{"predictions":[{"embeddings":{"values":[0.1,0.2],"statistics":{"truncated":true,"token_count":2048}}}]}"""
    val (res, lines) = EchoedCredentials.logged(
      providerFor(new RecordingHttp((_, _) => HttpResponse(200, raw, Map.empty)))
        .embed(EmbeddingRequest(Seq(secretInput), modelCfg005))
    )
    res.toOption.get.embeddings shouldBe Seq(Vector(0.1, 0.2))
    res.toOption.get.usage shouldBe Some(EmbeddingUsage(promptTokens = 2048, totalTokens = 2048))
    val warnings = lines.filter(_.contains("truncated"))
    warnings should not be empty
    warnings.foreach(w => (w should not).include(secretInput))
  }

  it should "return a parse error on count mismatch, missing fields, or invalid JSON" in {
    val short = new RecordingHttp((_, _) => ok(Seq(Seq(0.1))))
    providerFor(short).embed(EmbeddingRequest(Seq("a", "b"), modelCfg005)).left.toOption.get shouldBe an[EmbeddingError]

    Seq("not json", "", """{"predictions":[{"embeddings":{}}]}""", """{"data":[]}""").foreach { raw =>
      val http = new RecordingHttp((_, _) => HttpResponse(200, raw, Map.empty))
      val err  = providerFor(http).embed(EmbeddingRequest(Seq("a"), modelCfg005)).left.toOption.get
      withClue(raw)(err shouldBe an[EmbeddingError])
    }
  }

  "batching" should "split text-embedding-005 inputs at 250 instances per request, preserve order, and sum usage" in {
    val texts = (1 to 260).map(i => s"t$i")
    val http  = new RecordingHttp((_, sent) => ok(vectorsFor(sent), sent.map(_ => Some(2))))
    val res   = providerFor(http).embed(EmbeddingRequest(texts, modelCfg005)).toOption.get

    VertexAIEmbeddingProvider.MaxTextsPerRequest shouldBe 250
    http.requests.size shouldBe 2
    http.textsOf(0).size shouldBe 250
    http.textsOf(1).size shouldBe 10
    http.textsOf(0) ++ http.textsOf(1) shouldBe texts
    res.embeddings.map(_.head) shouldBe texts.map(_.drop(1).toDouble)
    res.usage shouldBe Some(EmbeddingUsage(promptTokens = 520, totalTokens = 520))
    res.metadata("count") shouldBe "260"
  }

  it should "use one request for exactly 250 texts and two for 251 on text-embedding-005" in {
    val h250 = new RecordingHttp((_, sent) => ok(vectorsFor(sent)))
    providerFor(h250).embed(EmbeddingRequest((1 to 250).map(i => s"t$i"), modelCfg005)).isRight shouldBe true
    h250.requests.size shouldBe 1

    val h251 = new RecordingHttp((_, sent) => ok(vectorsFor(sent)))
    providerFor(h251).embed(EmbeddingRequest((1 to 251).map(i => s"t$i"), modelCfg005)).isRight shouldBe true
    h251.requests.size shouldBe 2
    h251.textsOf(0).size shouldBe 250
    h251.textsOf(1).size shouldBe 1
  }

  it should "split fewer than 250 long texts at the 20,000 estimated-token limit using UTF-8 bytes, preserving order and usage" in {
    VertexAIEmbeddingProvider.MaxEstimatedTokensPerRequest shouldBe 20000
    // 4 texts of 6,000 ASCII bytes each -> 3 fit in the first request (18,000 <= 20,000), 1 in the second
    val texts = (1 to 4).map(i => s"$i" + "a" * 5999)
    val http = new RecordingHttp((_, sent) => ok(sent.map(t => Seq(t.head.asDigit.toDouble)), sent.map(_ => Some(100))))
    val res  = providerFor(http).embed(EmbeddingRequest(texts, modelCfg005)).toOption.get

    http.requests.size shouldBe 2
    http.textsOf(0).size shouldBe 3
    http.textsOf(1).size shouldBe 1
    res.embeddings.map(_.head) shouldBe Seq(1.0, 2.0, 3.0, 4.0)
    res.usage shouldBe Some(EmbeddingUsage(promptTokens = 400, totalTokens = 400))

    // Multi-byte UTF-8: 4,000 chars of 'é' are 8,000 bytes each, so 3 texts (24,000 bytes) split into 2 + 1
    val utf8Texts = (1 to 3).map(_ => "é" * 4000)
    val utf8Http  = new RecordingHttp((_, sent) => ok(sent.zipWithIndex.map { case (_, i) => Seq(i.toDouble) }))
    providerFor(utf8Http).embed(EmbeddingRequest(utf8Texts, modelCfg005)).isRight shouldBe true
    utf8Http.requests.size shouldBe 2
    utf8Http.textsOf(0).size shouldBe 2
    utf8Http.textsOf(1).size shouldBe 1

    // A single text over 20,000 bytes still goes out in its own request rather than being dropped or looping
    val huge     = "x" * 21000
    val hugeHttp = new RecordingHttp((_, sent) => ok(sent.map(_ => Seq(9.0))))
    val hugeRes  = providerFor(hugeHttp).embed(EmbeddingRequest(Seq(huge), modelCfg005)).toOption.get
    hugeHttp.requests.size shouldBe 1
    hugeRes.embeddings shouldBe Seq(Vector(9.0))
  }

  it should "send one input text per request for every gemini-embedding-* model, preserve order, and sum usage" in {
    Seq("gemini-embedding-001", "gemini-embedding-2").foreach { model =>
      val texts = (1 to 3).map(i => s"t$i")
      val http  = new RecordingHttp((_, sent) => ok(vectorsFor(sent), sent.map(_ => Some(5))))
      val mCfg  = if (model == "gemini-embedding-001") modelCfgGem else EmbeddingModelConfig(ModelName(model), 3072)
      val res   = providerFor(http, cfg(model = model)).embed(EmbeddingRequest(texts, mCfg)).toOption.get

      withClue(model) {
        http.requests.size shouldBe 3
        (0 until 3).foreach(i => http.textsOf(i).size shouldBe 1)
        res.embeddings.map(_.head) shouldBe Seq(1.0, 2.0, 3.0)
        res.usage shouldBe Some(EmbeddingUsage(promptTokens = 15, totalTokens = 15))
      }
    }
  }

  it should "stop at the first failing batch and fail the whole call" in {
    val texts = (1 to 260).map(i => s"t$i")
    val http = new RecordingHttp((i, sent) =>
      if (i == 1) HttpResponse(500, """{"error":{"code":500,"message":"boom"}}""", Map.empty)
      else ok(vectorsFor(sent))
    )
    val res = providerFor(http).embed(EmbeddingRequest(texts, modelCfg005))
    res.left.toOption.get shouldBe a[ServiceError]
    http.requests.size shouldBe 2
  }

  it should "return an empty response without making any HTTP call for empty input" in {
    val http = new RecordingHttp((_, _) => ok(Seq.empty))
    val res  = providerFor(http).embed(EmbeddingRequest(Seq.empty, modelCfg005)).toOption.get
    res.embeddings shouldBe empty
    res.metadata("count") shouldBe "0"
    http.requests shouldBe empty
  }

  "errors" should "map 429 to RateLimitError with retryAfter from Retry-After header or google.rpc.RetryInfo" in {
    val withHeader = new RecordingHttp((_, _) =>
      HttpResponse(
        429,
        """{"error":{"code":429,"message":"Resource exhausted","status":"RESOURCE_EXHAUSTED"}}""",
        Map("retry-after" -> Seq("12"))
      )
    )
    providerFor(withHeader).embed(EmbeddingRequest(Seq("a"), modelCfg005)).left.toOption.get match {
      case e: RateLimitError =>
        e.provider shouldBe ProviderId("vertexai")
        e.retryAfter shouldBe Some(12.seconds)
      case other => fail(s"expected RateLimitError, got $other")
    }

    val withRetryInfo = new RecordingHttp((_, _) =>
      HttpResponse(
        429,
        """{"error":{"code":429,"message":"Quota exceeded","status":"RESOURCE_EXHAUSTED","details":[{"@type":"type.googleapis.com/google.rpc.RetryInfo","retryDelay":"16.5s"}]}}""",
        Map.empty
      )
    )
    providerFor(withRetryInfo).embed(EmbeddingRequest(Seq("a"), modelCfg005)).left.toOption.get match {
      case e: RateLimitError =>
        e.provider shouldBe ProviderId("vertexai")
        e.retryAfter shouldBe Some(16500.millis)
      case other => fail(s"expected RateLimitError, got $other")
    }
  }

  it should "map 401/403 to AuthenticationError, 400 to ValidationError, 404 to ModelNotFoundError, and 500 to ServiceError" in {
    def errFor(status: Int, body: String) =
      providerFor(new RecordingHttp((_, _) => HttpResponse(status, body, Map.empty)))
        .embed(EmbeddingRequest(Seq("a"), modelCfg005))
        .left
        .toOption
        .get

    errFor(401, """{"error":{"code":401,"message":"Invalid token"}}""") shouldBe an[AuthenticationError]
    errFor(403, """{"error":{"code":403,"message":"Permission denied"}}""") shouldBe an[AuthenticationError]
    errFor(400, """{"error":{"code":400,"message":"Bad request"}}""") shouldBe a[ValidationError]
    errFor(404, """{"error":{"code":404,"message":"Publisher model not found"}}""") shouldBe a[ModelNotFoundError]
    errFor(500, """{"error":{"code":500,"message":"Internal error"}}""") shouldBe a[ServiceError]
  }

  it should "retry once with a refreshed token after a 401 response" in {
    val currentEnvToken = new AtomicReference(testToken)
    val http = new ScriptedPost({
      case 0 =>
        currentEnvToken.set(refreshedTok)
        Right(HttpResponse(401, """{"error":{"code":401,"message":"Token expired"}}""", Map.empty))
      case 1 =>
        Right(ok(Seq(Seq(0.42))))
      case n => fail(s"unexpected call $n")
    })
    val p = providerFor(
      http,
      env = {
        case "GOOGLE_ACCESS_TOKEN" => Some(currentEnvToken.get())
        case _                     => None
      }
    )
    // Stub a credential file path so invalidation triggers a fresh fetch instead of keeping the cached env token
    val res = p.embed(EmbeddingRequest(Seq("hi"), modelCfg005))
    res.toOption.get.embeddings shouldBe Seq(Vector(0.42))
    http.calls.get shouldBe 2
  }

  it should "pass CancelledError, NetworkError, and TimeoutError through unchanged" in {
    val cancel = new ScriptedPost(_ => Left(CancelledError("http.POST")))
    providerFor(cancel).embed(EmbeddingRequest(Seq("a"), modelCfg005)) should matchPattern {
      case Left(_: CancelledError) =>
    }
    val net = NetworkError("connection reset", None, "https://us-central1-aiplatform.googleapis.com")
    providerFor(new ScriptedPost(_ => Left(net))).embed(EmbeddingRequest(Seq("a"), modelCfg005)) shouldBe Left(net)
    val late = TimeoutError("timed out", 1.second, "http.POST")
    providerFor(new ScriptedPost(_ => Left(late))).embed(EmbeddingRequest(Seq("a"), modelCfg005)) shouldBe Left(late)
  }

  it should "redact secrets in error bodies and keep them out of logs and config toString" in {
    (cfg(apiKey = Some(testToken)).toString should not).include(testToken)

    val (result, lines) = EchoedCredentials.logged(
      providerFor(new RecordingHttp((_, _) => HttpResponse(500, EchoedCredentials.JsonError, Map.empty)))
        .embed(EmbeddingRequest(Seq("a"), modelCfg005))
    )
    val err = result.left.toOption.get
    err.message should include("[REDACTED]")
    EchoedCredentials.leaked(err.message) shouldBe empty
    lines.flatMap(EchoedCredentials.leaked) shouldBe empty
  }

  "config validation" should "reject missing project, non-positive outputDimensionality, and insecure non-loopback baseUrl" in {
    VertexAIEmbeddingProvider.buildConfig(
      EmbeddingProviderSection(),
      EmbeddingConfigContext(Some(ModelName("text-embedding-005")))
    ) should matchPattern { case Left(_: ConfigurationError) => }

    VertexAIEmbeddingProvider.buildConfig(
      EmbeddingProviderSection(extras = Map("project" -> projectId, "outputDimensionality" -> "0")),
      EmbeddingConfigContext(Some(ModelName("text-embedding-005")))
    ) should matchPattern { case Left(_: ConfigurationError) => }

    VertexAIEmbeddingProvider.buildConfig(
      EmbeddingProviderSection(
        baseUrl = Some(BaseUrl("http://evil.example.com/v1")),
        extras = Map("project" -> projectId)
      ),
      EmbeddingConfigContext(Some(ModelName("text-embedding-005")))
    ) should matchPattern { case Left(_: ConfigurationError) => }

    VertexAIEmbeddingProvider.build(
      cfg(base = "http://evil.example.com/v1"),
      EmbeddingBuildContext()
    ) should matchPattern { case Left(_: ConfigurationError) => }
  }

  "the real local HTTP wire" should "POST to the Vertex :predict path with Bearer auth and parse vectors and usage" in {
    val seenPath   = new AtomicReference("")
    val seenMethod = new AtomicReference("")
    val seenAuth   = new AtomicReference("")
    val seenBody   = new AtomicReference("")
    val predictPath =
      s"/v1/projects/$projectId/locations/$location/publishers/google/models/text-embedding-005:predict"

    LocalProviderTestServer.withServer(predictPath) { ex =>
      seenMethod.set(ex.getRequestMethod)
      seenPath.set(ex.getRequestURI.getPath)
      seenAuth.set(ex.getRequestHeaders.getFirst("Authorization"))
      seenBody.set(new String(ex.getRequestBody.readAllBytes(), StandardCharsets.UTF_8))
      LocalProviderTestServer.sendJsonResponse(ex, 200, predictBody(Seq(Seq(0.25, 0.5)), Seq(Some(4))))
    } { base =>
      val http = Llm4sHttpClient.create()
      val res = providerFor(http, cfg(base = s"$base/v1", outputDim = Some(512)), Some(VertexAITaskType.RetrievalQuery))
        .embed(EmbeddingRequest(Seq("hi"), modelCfg005))
      res.toOption.get.embeddings shouldBe Seq(Vector(0.25, 0.5))
      res.toOption.get.usage shouldBe Some(EmbeddingUsage(4, 4))
      seenMethod.get shouldBe "POST"
      seenPath.get shouldBe predictPath
      seenAuth.get shouldBe s"Bearer $testToken"
      val sent = read(seenBody.get)
      sent("instances")(0)("content").str shouldBe "hi"
      sent("instances")(0)("task_type").str shouldBe "RETRIEVAL_QUERY"
      sent("parameters")("outputDimensionality").num.toInt shouldBe 512
    }
  }

  it should "map a real local HTTP 429 to RateLimitError" in {
    val predictPath =
      s"/v1/projects/$projectId/locations/$location/publishers/google/models/text-embedding-005:predict"
    LocalProviderTestServer.withServer(predictPath) { ex =>
      ex.getResponseHeaders.add("Retry-After", "9")
      LocalProviderTestServer.sendJsonResponse(
        ex,
        429,
        """{"error":{"code":429,"message":"Rate limit exceeded","status":"RESOURCE_EXHAUSTED"}}"""
      )
    } { base =>
      val res = providerFor(Llm4sHttpClient.create(), cfg(base = s"$base/v1"))
        .embed(EmbeddingRequest(Seq("hi"), modelCfg005))
      res.left.toOption.get match {
        case e: RateLimitError => e.retryAfter shouldBe Some(9.seconds)
        case other             => fail(s"expected RateLimitError, got $other")
      }
    }
  }
}
