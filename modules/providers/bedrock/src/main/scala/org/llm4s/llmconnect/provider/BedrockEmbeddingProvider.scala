package org.llm4s.llmconnect.provider

import org.llm4s.config.BedrockConfigKeys.{ DIMENSIONS_KEY, NORMALIZE_KEY, PROFILE_KEY, REGION_KEY }
import org.llm4s.error.{ CancelledError, ConfigurationError, EmbeddingError }
import org.llm4s.llmconnect.config.{ BedrockConfig, EmbeddingProviderConfig }
import org.llm4s.llmconnect.model.{ EmbeddingRequest, EmbeddingResponse, EmbeddingUsage, InputPurpose }
import org.llm4s.llmconnect.spi.{
  EmbeddingBuildContext,
  EmbeddingConfigContext,
  EmbeddingConfigSpec,
  EmbeddingProviderDescriptor,
  EmbeddingProviderSection,
  ProviderConfigKey
}
import org.llm4s.syntax.toResult
import org.llm4s.types.ProviderModelTypes.{ BaseUrl, ModelName, ProviderId }
import org.llm4s.types.Result

import org.slf4j.LoggerFactory
import software.amazon.awssdk.core.SdkBytes
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClient
import software.amazon.awssdk.services.bedrockruntime.model.{ InvokeModelRequest, InvokeModelResponse }

import java.util.Locale
import scala.concurrent.duration.*
import scala.util.Try

/**
 * Embedding provider for the text embedding models on AWS Bedrock, through `InvokeModel` (#4498): Amazon Titan Text
 * Embeddings V2 and Cohere Embed (English v3, Multilingual v3 and v4).
 *
 * It signs, routes and reports errors as the chat client [[BedrockClient]] does, and its section has the same keys:
 *
 * {{{
 * llm4s.embeddings.model = "bedrock/amazon.titan-embed-text-v2:0"
 * llm4s.embeddings.bedrock {
 *   region     = "eu-west-1"   # or the variable AWS_REGION
 *   dimensions = 512           # optional
 * }
 * }}}
 *
 * Titan takes one text per request, so a request of many texts is as many calls, one after the other. Cohere takes up
 * to [[BedrockEmbeddingProvider.MaxCohereTexts]] texts per call. The first failing call fails the whole request.
 *
 * Cohere embeds a query and a document differently; the request's [[org.llm4s.llmconnect.model.InputPurpose]] decides
 * which. Titan embeds both alike.
 *
 * The provider calls Bedrock through the AWS SDK, so it ignores an HTTP client supplied by the caller. The proxy and
 * TLS settings of `llm4s.http` apply.
 */
object BedrockEmbeddingProvider extends EmbeddingProviderDescriptor {

  val id: ProviderId = BedrockProvider.id

  /** The most texts Cohere Embed accepts in one call. */
  val MaxCohereTexts: Int = 96

  override val configSpec: EmbeddingConfigSpec = EmbeddingConfigSpec(
    extras = BedrockProvider.connectionKeys ++ Seq(
      ProviderConfigKey.optional(
        DIMENSIONS_KEY,
        "the size of the vectors, for Titan Text Embeddings V2 and Cohere Embed v4; the model's own size without it"
      ),
      ProviderConfigKey.optional(
        NORMALIZE_KEY,
        "whether Titan Text Embeddings V2 returns vectors of length 1; the model's own default, true, without it"
      )
    )
  )

  /** The size of the vectors when the section sets no `dimensions`. */
  override val modelDimensions: Map[ModelName, Int] = Map(
    ModelName("amazon.titan-embed-text-v2:0") -> 1024,
    ModelName("cohere.embed-english-v3")      -> 1024,
    ModelName("cohere.embed-multilingual-v3") -> 1024,
    ModelName("cohere.embed-v4:0")            -> 1536
  )

  /** The size of every model this provider accepts, also by another of its names (`us.cohere.embed-v4:0`, an ARN). */
  override def dimensionsOf(model: ModelName): Option[Int] =
    Family.of(model).toOption.map(_.size)

  /** The section's settings, checked, so that a mistake in them is reported when the configuration is loaded. */
  override def buildConfig(
    section: EmbeddingProviderSection,
    context: EmbeddingConfigContext
  ): Result[EmbeddingProviderConfig] =
    for {
      model  <- EmbeddingConfigSpec.resolveModel(id, context.modelOverride, configSpec)
      region <- regionOf(section.extra)
      config = EmbeddingProviderConfig(
        id,
        section.baseUrl.getOrElse(regionalEndpoint(region)),
        model,
        timeouts = section.timeouts,
        extras = section.extras
      )
      _ <- Settings.of(config)
    } yield config

  /** Builds the provider. `context.httpClient` is ignored: requests go through the AWS SDK. */
  def build(config: EmbeddingProviderConfig, context: EmbeddingBuildContext): Result[EmbeddingProvider] =
    fromConfig(config)

  /** The embedding provider for `cfg`, or why its settings cannot be used. It sends no request. */
  def fromConfig(cfg: EmbeddingProviderConfig): Result[EmbeddingProvider] =
    for {
      settings <- Settings.of(cfg)
      timeout = cfg.timeouts.requestOr(DefaultTimeout)
      client <- Try(
        BedrockClient.syncClient(settings.connection, BedrockClient.credentialsFor(settings.connection), Some(timeout))
      ).toResult
    } yield new Provider(settings, client, timeout)

  /** How long one call may take when the section sets no `timeouts.request`, as for the other embedding providers. */
  private val DefaultTimeout: FiniteDuration = 120.seconds

  private def section: String = EmbeddingConfigSpec.sectionPath(id)

  private def regionOf(extra: String => Option[String]): Result[String] =
    extra(REGION_KEY)
      .filter(_.trim.nonEmpty)
      .toRight(ConfigurationError(s"Missing the AWS region: set $section.$REGION_KEY"))

  private def regionalEndpoint(region: String): BaseUrl = BaseUrl(s"https://bedrock-runtime.$region.amazonaws.com")

  /**
   * The kinds of embedding model on Bedrock whose request and response this provider knows: the `size` of their vectors,
   * and the `dimensions` a request can ask for instead.
   */
  private enum Family(val size: Int, val dimensions: Seq[Int], val normalizes: Boolean, val textsPerCall: Int) {
    case TitanV2  extends Family(1024, Seq(256, 512, 1024), normalizes = true, textsPerCall = 1)
    case CohereV3 extends Family(1024, Seq.empty, normalizes = false, textsPerCall = MaxCohereTexts)
    case CohereV4 extends Family(1536, Seq(256, 512, 1024, 1536), normalizes = false, textsPerCall = MaxCohereTexts)
  }

  private object Family {

    /** The family of `model`: a model id, or an inference profile id or ARN that ends with one. */
    def of(model: ModelName): Result[Family] = {
      val name = model.asString.toLowerCase(Locale.ROOT)
      if (name.contains("amazon.titan-embed-text-v2")) Right(TitanV2)
      else if (name.contains("cohere.embed-v4")) Right(CohereV4)
      else if (name.contains("cohere.embed-english-v3") || name.contains("cohere.embed-multilingual-v3"))
        Right(CohereV3)
      else
        Left(
          ConfigurationError(
            s"Bedrock embeddings do not know the model '${model.asString}'. " +
              s"Known: ${modelDimensions.keys.map(_.asString).toSeq.sorted.mkString(", ")}"
          )
        )
    }
  }

  /** The settings of a config, read once. `connection` says where a call goes and how it is signed. */
  final private case class Settings(connection: BedrockConfig, dimensions: Option[Int], normalize: Option[Boolean]) {

    /** The family of `model`, unless a setting asks for something the model does not have. */
    def familyOf(model: ModelName): Result[Family] =
      Family.of(model).flatMap { family =>
        if (dimensions.exists(size => !family.dimensions.contains(size)))
          Left(
            ConfigurationError(
              if (family.dimensions.isEmpty)
                s"$section.$DIMENSIONS_KEY: the vectors of ${model.asString} have one size, so remove the setting"
              else
                s"$section.$DIMENSIONS_KEY for ${model.asString} must be one of ${family.dimensions.mkString(", ")}"
            )
          )
        else if (normalize.isDefined && !family.normalizes)
          Left(
            ConfigurationError(s"$section.$NORMALIZE_KEY: ${model.asString} has no such setting, so remove it")
          )
        else Right(family)
      }
  }

  private object Settings {

    def of(cfg: EmbeddingProviderConfig): Result[Settings] =
      for {
        region      <- regionOf(cfg.extra)
        credentials <- BedrockProvider.credentialsOf(section, cfg.extra)
        profile = cfg.extra(PROFILE_KEY)
        _          <- BedrockConfig.checked(cfg.model, region, credentials, profile)
        dimensions <- parsed(cfg, DIMENSIONS_KEY, "a whole number")(_.toIntOption)
        normalize  <- parsed(cfg, NORMALIZE_KEY, "true or false")(_.toBooleanOption)
        settings = Settings(
          // Only what a connection needs: an embedding call has no conversation to fit into a context window.
          BedrockConfig(
            region = region,
            model = cfg.model,
            contextWindow = 0,
            reserveCompletion = 0,
            credentials = credentials,
            profile = profile,
            // The region's own endpoint is left to the SDK, which also knows the ones of other AWS partitions.
            endpointUrl = Option.when(cfg.baseUrl != regionalEndpoint(region))(cfg.baseUrl),
            timeouts = cfg.timeouts,
            network = cfg.network
          ),
          dimensions,
          normalize
        )
        _ <- settings.familyOf(cfg.model)
      } yield settings

    private def parsed[A](cfg: EmbeddingProviderConfig, key: String, expected: String)(
      read: String => Option[A]
    ): Result[Option[A]] =
      cfg.extra(key).map(_.trim).filter(_.nonEmpty) match {
        case None => Right(None)
        case Some(text) =>
          read(text).map(Some(_)).toRight(ConfigurationError(s"$section.$key must be $expected"))
      }
  }

  /** What one call returned: its vectors, in the order of the texts it carried, and the tokens it counted, if reported. */
  final private case class Batch(vectors: Seq[Seq[Double]], tokens: Option[Int])

  final private class Provider(settings: Settings, client: BedrockRuntimeClient, timeout: FiniteDuration)
      extends EmbeddingProvider {

    private val logger = LoggerFactory.getLogger(getClass)

    override def embed(request: EmbeddingRequest): Result[EmbeddingResponse] =
      CancelledError.attempt("bedrock.embed") {
        val model = request.model.name
        settings.familyOf(model).flatMap { family =>
          request.input
            .grouped(family.textsPerCall)
            .foldLeft[Result[Vector[Batch]]](Right(Vector.empty))((done, texts) =>
              done.flatMap(batches => call(model, family, texts, request.purpose).map(batches :+ _))
            )
            .map { batches =>
              EmbeddingResponse(
                embeddings = batches.flatMap(_.vectors),
                metadata = Map(
                  "provider" -> id.asString,
                  "model"    -> model.asString,
                  "count"    -> request.input.size.toString
                ),
                usage = usageOf(batches)
              )
            }
        }
      }

    /** The tokens of every call, or nothing when one of them reported none: a partial count would look like a total. */
    private def usageOf(batches: Seq[Batch]): Option[EmbeddingUsage] = {
      val counts = batches.flatMap(_.tokens)
      Option.when(batches.nonEmpty && counts.size == batches.size) {
        val tokens = counts.sum
        EmbeddingUsage(promptTokens = tokens, totalTokens = tokens)
      }
    }

    private def call(model: ModelName, family: Family, texts: Seq[String], purpose: InputPurpose): Result[Batch] = {
      logger.debug(s"[BedrockEmbeddingProvider] InvokeModel model=${model.asString} inputs=${texts.size}")
      val request = InvokeModelRequest
        .builder()
        .modelId(model.asString)
        .contentType("application/json")
        .accept("application/json")
        .body(SdkBytes.fromUtf8String(body(family, texts, purpose).render()))
        .build()
      Try(client.invokeModel(request)).toEither.left
        .map(BedrockClient.toError(_, settings.connection, model, "bedrock.embed", Some(timeout)))
        .flatMap { response =>
          Try(read(family, response, texts.size)).toEither.left.map { error =>
            EmbeddingError(
              code = None,
              message = s"Cannot read the answer of ${model.asString}: ${error.getMessage}",
              provider = id
            )
          }
        }
    }

    private def body(family: Family, texts: Seq[String], purpose: InputPurpose): ujson.Obj =
      family match {
        case Family.TitanV2 =>
          val json = ujson.Obj("inputText" -> texts.mkString)
          settings.dimensions.foreach(size => json("dimensions") = size)
          settings.normalize.foreach(unitLength => json("normalize") = unitLength)
          json
        case Family.CohereV3 | Family.CohereV4 =>
          val json = ujson.Obj(
            "texts" -> texts,
            "input_type" -> (purpose match {
              case InputPurpose.Document => "search_document"
              case InputPurpose.Query    => "search_query"
            }),
            "embedding_types" -> Seq("float")
          )
          settings.dimensions.foreach(size => json("output_dimension") = size)
          json
      }

    /**
     * The vectors of one answer. There must be one per text, since a short answer would pair vectors with the wrong
     * texts, and each must have the size that was asked for.
     */
    private def read(family: Family, response: InvokeModelResponse, expected: Int): Batch = {
      val json = ujson.read(response.body().asUtf8String())
      val batch = family match {
        case Family.TitanV2 =>
          Batch(Seq(vector(json("embedding"))), json.obj.get("inputTextTokenCount").map(_.num.toInt))
        case Family.CohereV3 | Family.CohereV4 =>
          // Asked for by type, the vectors come back by type; an answer without types holds them directly.
          val vectors = json("embeddings") match {
            case byType: ujson.Obj => byType("float")
            case plain             => plain
          }
          Batch(vectors.arr.map(vector).toSeq, tokensInHeader(response))
      }
      if (batch.vectors.size != expected)
        throw new IllegalStateException(s"expected $expected vectors but received ${batch.vectors.size}")
      for {
        size  <- settings.dimensions
        other <- batch.vectors.map(_.size).find(_ != size)
      } throw new IllegalStateException(s"expected vectors of $size numbers but received one of $other")
      batch
    }

    private def vector(json: ujson.Value): Seq[Double] = json.arr.map(_.num).toVector

    /** Cohere's body has no token count; Bedrock sends it in a header, which is not documented and so may be missing. */
    private def tokensInHeader(response: InvokeModelResponse): Option[Int] = {
      val header = response.sdkHttpResponse().firstMatchingHeader("x-amzn-bedrock-input-token-count")
      Option.when(header.isPresent)(header.get).flatMap(_.toIntOption)
    }
  }
}
