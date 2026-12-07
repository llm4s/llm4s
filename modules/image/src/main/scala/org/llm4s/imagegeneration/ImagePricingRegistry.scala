package org.llm4s.imagegeneration

/**
 * Registry of image generation model pricing.
 *
 * Provides per-image cost lookup for supported image generation models.
 * Costs are in USD per image and vary by model, size, and quality.
 *
 * Two kinds of price:
 *  - per token, for the GPT Image models OpenAI prices by token (`gpt-image-2` on, `gpt-image-1.5`,
 *    `gpt-image-1-mini`, `chatgpt-image-latest`): applied to the `usage` OpenAI reports ([[tokenCost]]);
 *  - per image, by model, quality and size ([[costPerImage]]), for a response without `usage`.
 *
 * [[imageCost]] prices one [[GeneratedImage]] by what the provider reports it used (its usage, quality and size),
 * which is what the instrumented client records.
 *
 * Pricing sources:
 *  - OpenAI: https://developers.openai.com/api/docs/pricing and the image generation guide's cost table
 *  - Stability AI: https://platform.stability.ai/pricing
 *
 * @see [[org.llm4s.model.ModelPricing]] for LLM token-based pricing
 */
object ImagePricingRegistry {

  /**
   * Pricing entry for an image generation model configuration.
   *
   * @param costPerImage Cost in USD per generated image
   * @param model Model identifier
   * @param quality Quality level (e.g., "standard", "hd")
   * @param size Image size descriptor (e.g., "1024x1024")
   */
  case class ImagePricingEntry(
    costPerImage: Double,
    model: String,
    quality: String,
    size: String
  )

  /**
   * Known pricing entries for image generation models.
   *
   * Prices are approximate and may change. For the most accurate pricing,
   * consult the provider's pricing page.
   *
   * A size of `*` prices every size of that model and quality.
   *
   * Last verified: November 2026 (gpt-image-1.5 and gpt-image-1-mini from OpenAI's image generation guide)
   */
  private val pricingTable: Map[(String, String, String), Double] = Map(
    // gpt-image-1.5
    ("gpt-image-1.5", "low", "1024x1024")    -> 0.009,
    ("gpt-image-1.5", "low", "1024x1536")    -> 0.013,
    ("gpt-image-1.5", "low", "1536x1024")    -> 0.013,
    ("gpt-image-1.5", "medium", "1024x1024") -> 0.034,
    ("gpt-image-1.5", "medium", "1024x1536") -> 0.050,
    ("gpt-image-1.5", "medium", "1536x1024") -> 0.050,
    ("gpt-image-1.5", "high", "1024x1024")   -> 0.133,
    ("gpt-image-1.5", "high", "1024x1536")   -> 0.200,
    ("gpt-image-1.5", "high", "1536x1024")   -> 0.200,
    // gpt-image-1-mini
    ("gpt-image-1-mini", "low", "1024x1024")    -> 0.005,
    ("gpt-image-1-mini", "low", "1024x1536")    -> 0.006,
    ("gpt-image-1-mini", "low", "1536x1024")    -> 0.006,
    ("gpt-image-1-mini", "medium", "1024x1024") -> 0.011,
    ("gpt-image-1-mini", "medium", "1024x1536") -> 0.015,
    ("gpt-image-1-mini", "medium", "1536x1024") -> 0.015,
    ("gpt-image-1-mini", "high", "1024x1024")   -> 0.036,
    ("gpt-image-1-mini", "high", "1024x1536")   -> 0.052,
    ("gpt-image-1-mini", "high", "1536x1024")   -> 0.052,
    // gpt-image-1
    ("gpt-image-1", "low", "1024x1024")    -> 0.011,
    ("gpt-image-1", "low", "1536x1024")    -> 0.016,
    ("gpt-image-1", "low", "1024x1536")    -> 0.016,
    ("gpt-image-1", "low", "auto")         -> 0.011,
    ("gpt-image-1", "medium", "1024x1024") -> 0.042,
    ("gpt-image-1", "medium", "1536x1024") -> 0.063,
    ("gpt-image-1", "medium", "1024x1536") -> 0.063,
    ("gpt-image-1", "medium", "auto")      -> 0.042,
    ("gpt-image-1", "high", "1024x1024")   -> 0.167,
    ("gpt-image-1", "high", "1536x1024")   -> 0.250,
    ("gpt-image-1", "high", "1024x1536")   -> 0.250,
    ("gpt-image-1", "high", "auto")        -> 0.167,
    // dall-e-3
    ("dall-e-3", "standard", "1024x1024") -> 0.040,
    ("dall-e-3", "standard", "1024x1792") -> 0.080,
    ("dall-e-3", "standard", "1792x1024") -> 0.080,
    ("dall-e-3", "hd", "1024x1024")       -> 0.080,
    ("dall-e-3", "hd", "1024x1792")       -> 0.120,
    ("dall-e-3", "hd", "1792x1024")       -> 0.120,
    // dall-e-2
    ("dall-e-2", "standard", "1024x1024") -> 0.020,
    ("dall-e-2", "standard", "512x512")   -> 0.018,
    ("dall-e-2", "standard", "256x256")   -> 0.016,
    // stability-ai defaults: SDXL is priced per image whatever its size
    ("stable-diffusion-xl-1024-v1-0", "standard", "*") -> 0.002
  )

  /**
   * USD per million tokens: text input, image input, image output and text output (`None` where OpenAI lists no
   * text output price). From OpenAI's pricing page, November 2026.
   */
  final private case class TokenRates(textIn: Double, imageIn: Double, imageOut: Double, textOut: Option[Double])

  private val tokenRates: Map[String, TokenRates] = {
    val gen2  = TokenRates(5.0, 8.0, 30.0, None)
    val gen15 = TokenRates(5.0, 8.0, 32.0, Some(10.0))
    val mini  = TokenRates(2.0, 2.5, 8.0, None)
    val gen2Id = Seq(
      "gpt-image-2",
      "gpt-image-2.5-sunburst",
      "gpt-image-2.5-flare",
      "gpt-image-2.6-sunburst",
      "gpt-image-2.6-flare"
    )
    gen2Id.map(_ -> gen2).toMap ++ Map(
      "gpt-image-1.5"        -> gen15,
      "chatgpt-image-latest" -> gen15,
      "gpt-image-1-mini"     -> mini
    )
  }

  private val SnapshotSuffix = "-\\d{4}-\\d{2}-\\d{2}$".r

  /** `model` without a dated snapshot suffix: `gpt-image-2-2026-04-21` is priced as `gpt-image-2`. */
  private def baseModel(model: String): String = SnapshotSuffix.replaceFirstIn(model, "")

  /**
   * The cost of `usage` on `model`, for a model priced by token; `None` for another model, or when `usage` has text
   * output tokens and the model lists no price for them.
   */
  def tokenCost(model: String, usage: ImageTokenUsage): Option[Double] =
    tokenRates.get(baseModel(model)).flatMap { r =>
      val textOut =
        if (usage.outputTextTokens == 0) Some(0.0) else r.textOut.map(_ * usage.outputTextTokens)
      textOut.map { out =>
        (usage.inputTextTokens * r.textIn + usage.inputImageTokens * r.imageIn +
          usage.outputImageTokens * r.imageOut + out) / 1e6
      }
    }

  /**
   * The cost of one generated image on `model`: from its token usage when the provider reported one and the model
   * is priced by token, else per image by the quality it reports (else `requestedQuality`, else `standard`) and the
   * size it reports. `None` when neither prices it.
   */
  def imageCost(model: String, image: GeneratedImage, requestedQuality: Option[String]): Option[Double] =
    image.usage
      .flatMap(tokenCost(model, _))
      .orElse(
        costPerImageWithDefaults(model, image.quality.filter(_.nonEmpty).orElse(requestedQuality), image.size)
      )

  /**
   * Look up the cost per image for a given model, quality, and size.
   *
   * @param model Model name (e.g., "gpt-image-1", "dall-e-3")
   * @param quality Quality level (e.g., "standard", "hd", "low", "medium", "high")
   * @param size Image size as "WxH" string (e.g., "1024x1024")
   * @return Cost in USD per image, or None if pricing is unknown
   */
  def costPerImage(model: String, quality: String, size: String): Option[Double] = {
    val m = baseModel(model)
    pricingTable.get((m, quality, size)).orElse(pricingTable.get((m, quality, "*")))
  }

  /**
   * Look up the cost per image with automatic quality defaulting.
   *
   * Uses "standard" as the default quality if the provided quality is `None` or empty. Any other quality is looked
   * up as given, so an unknown one (`Some("ultra")`) gives `None`, not the standard price.
   *
   * @param model Model name
   * @param quality Quality level (defaults to "standard" if None or empty)
   * @param size Image size as "WxH" string
   * @return Cost in USD per image, or None if pricing is unknown
   */
  def costPerImageWithDefaults(
    model: String,
    quality: Option[String],
    size: ImageSize
  ): Option[Double] = {
    val q       = quality.filter(_.nonEmpty).getOrElse("standard")
    val sizeStr = sizeToString(size)
    costPerImage(model, q, sizeStr)
  }

  /**
   * Estimate total cost for generating multiple images.
   *
   * @param model Model name
   * @param quality Quality level
   * @param size Image size
   * @param count Number of images to generate
   * @return Total estimated cost in USD, or None if pricing is unknown or `count` is negative; `0` images of a priced
   *         model cost `0.0`
   */
  def estimateCost(
    model: String,
    quality: Option[String],
    size: ImageSize,
    count: Int
  ): Option[Double] =
    if (count < 0) None else costPerImageWithDefaults(model, quality, size).map(_ * count)

  /**
   * List all known models in the pricing registry.
   */
  def knownModels: Set[String] =
    pricingTable.keys.map(_._1).toSet ++ tokenRates.keySet

  private def sizeToString(size: ImageSize): String = size match {
    case ImageSize.Auto         => "auto"
    case ImageSize.Custom(w, h) => s"${w}x$h"
    case s                      => s"${s.width}x${s.height}"
  }
}
