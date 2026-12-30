---
layout: page
title: Image Generation
description: "Generate and edit images from Scala with LLM4S: OpenAI GPT Image, Stability AI, Hugging Face or a Stable Diffusion server, with options."
search_title: "Generate images in Scala with LLM4S"
parent: Media, Speech and Decisions
nav_order: 1
grand_parent: User Guide
type: guide
module: llm4s-image
---

# Image Generation with LLM4S

`llm4s-image` generates images with OpenAI (GPT Image), Stability AI, Hugging Face Inference Providers, or a
Stable Diffusion server you run (the AUTOMATIC1111 web UI).

```sbt
libraryDependencies ++= Seq(
  "org.llm4s" %% "llm4s-core"  % "{{ site.data.project.latest_release }}",
  "org.llm4s" %% "llm4s-image" % "{{ site.data.project.latest_release }}"
)
```

---

## Core Concepts

Everything is in `org.llm4s.imagegeneration`:

- `ImageGenerationClient`: `generateImage(prompt, options)`, `generateImages(prompt, count, options)` and
  `editImage(...)`, each returning `Either[LLMError, ...]`.
- `ImageGeneration`: builds a client. `ImageGeneration.openAIClient`, `stabilityAIClient`, `huggingFaceClient` and
  `stableDiffusionClient` each return `Either[LLMError, ImageGenerationClient]`; `ImageGeneration.client(config)` takes
  a config (`OpenAIConfig`, `StabilityAIConfig`, `HuggingFaceConfig`, `StableDiffusionConfig`).
- `ImageGenerationOptions`: size, format, seed, negative prompt and the provider-specific options below.
- `GeneratedImage`: the image (base64 `data`, `format`, `size`, `prompt`, `seed`, `quality`, `usage`, and `url` when
  the provider returned one), with `bytes` (the decoded image, or a `Left`) and `saveToFile(path, overwrite = false)`. Saving
  writes a temporary file beside `path` and moves it into place; an existing file is a `Left` unless `overwrite` is
  true, and so is an image with no inline data (a URL-only response): download `url` yourself.

A `GeneratedImage` describes the image the provider returned, not the one you asked for. `format` and `size` are read
from the image's own bytes (PNG, JPEG, WebP and GIF headers), else from the provider's response, and only fall back
to what was sent when neither says: ask OpenAI for `Square512` and the image reports `Square1024`, the size it made.
`seed` is the seed the image was generated with when that is known (Stability AI's artifact seed, A1111's `info`, the
seed the Hugging Face client sent) and `None` otherwise; OpenAI takes no seed, so its images report `None`.

The library reads no API key for image generation itself: read the key from your application's configuration at its
edge and pass it in.

---

## OpenAI

`model` is a GPT Image model (any id starting `gpt-image`), used for both `generateImage` and `editImage`. The
default, `OpenAIConfig.DefaultModel`, is `gpt-image-2.6-sunburst`: the default of OpenAI's
[edits endpoint](https://developers.openai.com/api/reference/resources/images/methods/edit) and the replacement its
[deprecations page](https://developers.openai.com/api/docs/deprecations) names for the GPT Image models it is retiring
(checked 2026-11-24). The [models page](https://developers.openai.com/api/docs/models) also lists
`gpt-image-2.6-flare` (fast iteration) and `gpt-image-2.5-sunburst` / `-flare`.

OpenAI shut down `dall-e-2` and `dall-e-3` on 2026-05-12 and `gpt-image-1` on 2026-10-23, and shuts down
`gpt-image-1-mini`, `gpt-image-1.5` and `chatgpt-image-latest` on 2026-12-01 and `gpt-image-2` on 2027-02-10. The client
logs a warning, with the replacements, when it is built for one of them. It still sends a DALL·E id as given, for an
OpenAI-compatible server (`OpenAIConfig.baseUrl`) that accepts one.

The GPT Image models always return base64 image data and take no `style`: the client refuses
`responseFormat = Some("url")` and `style` for them before any request, and never sends `response_format`. They take
`outputFormat`, `outputCompression` and `background`; the image's `format` is read from its bytes, else the response's
`output_format`. `quality` is the one the response reports (`medium` is sent when you set none), and `usage` the
image's share of the response's token usage. The default timeout is two minutes: OpenAI's guide says a complex prompt
can take that long.
`editImage` sends `size = auto` unless you set one; besides the three standard sizes, `ImageSize.Custom(w, h)` is
passed through for the models that accept custom sizes (from `gpt-image-2` on: both sides divisible by 16, at most
3840x2160, as the [generations reference](https://developers.openai.com/api/reference/resources/images/methods/generate)
states).

```scala
import org.llm4s.imagegeneration._
import java.nio.file.Paths

def drawLighthouse(apiKey: String): Unit = {
  val result = for {
    client <- ImageGeneration.openAIClient(apiKey) // gpt-image-2.6-sunburst by default
    image  <- client.generateImage(
                "A watercolour of a lighthouse at dawn",
                ImageGenerationOptions(size = ImageSize.Square1024, quality = Some("high"))
              )
    saved  <- image.saveToFile(Paths.get("lighthouse.png"))
  } yield saved

  result match {
    case Right(image) => println(s"Saved a ${image.size} image")
    case Left(error)  => println(s"Error generating image: ${error.message}")
  }
}
```

---

## Stability AI

The default model, `stable-diffusion-xl-1024-v1-0`, takes only SDXL's 1024-class sizes, so each `ImageSize` is sent as
the SDXL size of its shape: the squares and `Auto` as 1024x1024, the landscapes as 1216x832, the portraits as
832x1216. A `Custom` size must be one SDXL takes (1024x1024, 1152x896, 896x1152, 1216x832, 832x1216, 1344x768,
768x1344, 1536x640, 640x1536), or the call is refused before it is sent. Other engines get the size you ask for.
`sampler` is sent only when you set `samplerName` (one of Stability's v1 values, such as `K_EULER_ANCESTRAL`), so the
API picks one itself by default. An error keeps the API's (redacted) message. An image the API filtered
(`finishReason: CONTENT_FILTERED`) is dropped with a warning, and a call whose every image was filtered is an
`InvalidPromptError`.

```scala
import org.llm4s.imagegeneration._

def drawWithStability(apiKey: String): Either[org.llm4s.error.LLMError, GeneratedImage] =
  for {
    client <- ImageGeneration.stabilityAIClient(apiKey) // model stable-diffusion-xl-1024-v1-0 by default
    image  <- client.generateImage("A cute robot reading a book, sci-fi concept art")
  } yield image
```

**Editing.** `editImage` posts a multipart form to Stability's v1 `image-to-image` endpoint when no mask is supplied,
or to `image-to-image/masking` with `mask_source=MASK_IMAGE_WHITE` when a mask is supplied (white mask areas are
redrawn, matching the other clients). Source and mask dimensions must match, and the output size cannot be changed
(`ImageSize.Auto` keeps the source image's size; passing any other `ImageEditOptions.size` different from the source
image is refused before any request is sent).
Use `ProviderImageEditOptions.StabilityAI(imageStrength = Some(0.35))` to control how closely an unmasked edit adheres
to the source image (`0.0` to `1.0`; omitted lets Stability use its default). `imageStrength` applies to unmasked
edits only and cannot be combined with a mask. Errors and `{"artifacts": [...]}` responses follow the same rules as
generation.

---

## Hugging Face

The client calls [Hugging Face Inference Providers](https://huggingface.co/docs/inference-providers/index) through
Hugging Face's own `hf-inference` provider: it posts the documented
[text-to-image request](https://huggingface.co/docs/inference-providers/tasks/text-to-image) (`inputs`, and
`parameters` with `guidance_scale`, `num_inference_steps`, `negative_prompt`, `width`, `height` and `seed`) to
`https://router.huggingface.co/hf-inference/models/<model>` and reads the image back as raw bytes. It needs an access
token with the "Make calls to Inference Providers" permission.

The default model is `stabilityai/stable-diffusion-3-medium-diffusers`, the text-to-image model the Hub
[lists as served by `hf-inference`](https://huggingface.co/models?inference_provider=hf-inference&pipeline_tag=text-to-image)
(checked 2026-11-24). A model that only third-party providers serve (fal, Replicate, WaveSpeed) takes their own request
formats, which this client does not send. `health()` asks the Hub
([`?expand[]=inferenceProviderMapping`](https://huggingface.co/docs/inference-providers/hub-api#get-model-providers))
whether `hf-inference` serves the configured model. `HuggingFaceConfig.baseUrl` overrides the router route, for a
proxy or a test server; with another `baseUrl`, `health()` reports `Unknown` without calling the Hub, so the token is
never sent to `huggingface.co`.

`hf-inference` returns one image per request, so `generateImages(prompt, count)` (1 to 4) sends `count` requests. Each
sends its own seed and its image reports it: `seed`, `seed + 1`, ... when you set one, a random seed each when you ask
for several without one, and none for a single image without one. An error keeps its real status: 400 is an
`ImageValidationError`, 401 and 403 an `ImageAuthenticationError`, 402 an `InsufficientResourcesError`, 429 an
`ImageRateLimitError`, and any other an `ImageServiceError` with that status, retryable only for 408 and 5xx. A blank
token is refused before any request.

```scala
import org.llm4s.imagegeneration._

def drawWithHuggingFace(token: String): Either[org.llm4s.error.LLMError, GeneratedImage] =
  for {
    client <- ImageGeneration.huggingFaceClient(apiKey = token)
    image  <- client.generateImage("A cute robot reading a book, sci-fi concept art")
  } yield image
```

---

## A Stable Diffusion server

This client connects to the [AUTOMATIC1111 stable-diffusion-webui](https://github.com/AUTOMATIC1111/stable-diffusion-webui)
API, running locally or on a server of yours (`http://localhost:7860` by default). For a server started with
`--api-auth user:pass`, pass `apiKey = Some("user:pass")`: a key with a `:` is sent as HTTP Basic credentials, on
every call and on `health()`; a key without one is sent as a Bearer token, for a proxy that checks one. The prompt
must not be blank and `count` must be 1 to 10. `ImageSize.Auto` sends no `width` or `height`, so the server uses its
model's default; each image reports the seed from A1111's `info`.

```scala
import org.llm4s.imagegeneration._

val lion = for {
  client <- ImageGeneration.stableDiffusionClient(baseUrl = "http://localhost:7860")
  image  <- client.generateImage(
              "A photorealistic portrait of a majestic lion",
              ImageGenerationOptions(
                size = ImageSize.Square512,
                negativePrompt = Some("cartoon, drawing, sketch, blurry")
              )
            )
} yield image
```

---

## Customizing Generation

`ImageGenerationOptions` holds every option; a provider ignores the ones it has no use for.

| Option | Type | Used by | Description |
|--------|------|---------|-------------|
| `size` | `ImageSize` | all | The size asked for; a provider that cannot make it sends the nearest it can (OpenAI GPT Image and SDXL send `Square512` as 1024x1024). `Square512` (default), `Square1024`, `Landscape768x512`, `Portrait512x768`, `Landscape1536x1024`, `Portrait1024x1536`, `Auto`, or `Custom(width, height)` |
| `format` | `ImageMediaType` | none | Only the label for an image whose bytes and response do not say its format (`MediaType.Png` by default; see [Media Types](media-types)). No provider converts the image: use `outputFormat` for OpenAI |
| `seed` | `Option[Long]` | Stable Diffusion, Stability AI, Hugging Face | A seed for reproducible results |
| `guidanceScale` | `Double` | Stable Diffusion, Stability AI, Hugging Face | How strictly the model follows the prompt (default 7.5) |
| `inferenceSteps` | `Int` | Stable Diffusion, Stability AI, Hugging Face | Diffusion steps (default 20) |
| `negativePrompt` | `Option[String]` | Stable Diffusion, Stability AI, Hugging Face | What you *don't* want to see |
| `samplerName` | `Option[String]` | Stable Diffusion, Stability AI | The sampler, sent as given and backend-specific: A1111's names (`Euler a`, its default) or Stability's v1 values (`K_EULER_ANCESTRAL`; unset lets the API choose). No value is valid for both |
| `quality` | `Option[String]` | OpenAI | GPT Image: `low`, `medium` (sent when unset), `high` or `auto`; `gpt-image-2.5-*` also `xhigh` and `max` |
| `style` | `Option[String]` | OpenAI legacy (DALL·E) | `vivid` or `natural`; refused for GPT Image |
| `responseFormat` | `Option[String]` | OpenAI legacy (DALL·E) | `url` or `b64_json`; GPT Image always returns base64 and `url` is refused |
| `outputFormat` | `Option[String]` | OpenAI GPT Image | `png`, `jpeg` or `webp` |
| `background` | `Option[String]` | OpenAI GPT Image | `transparent`, `opaque` or `auto` |
| `outputCompression` | `Option[Int]` | OpenAI GPT Image | 0 to 100, for `jpeg` and `webp` |
| `user` | `Option[String]` | OpenAI | An end-user identifier for abuse monitoring |

Image generation records metrics through `InstrumentedImageGenerationClient` and a `MetricsCollector`. The metrics are
declared in `ImageMetrics` and recorded through the collector's generic `increment` and `observe`, so any backend that
exports generic metrics exports them; see [Monitoring](observability/metrics) for the series. A call's cost is priced
per returned image by `ImagePricingRegistry.imageCost`: from the token usage OpenAI reports, at OpenAI's per-token
rates for the GPT Image models (the default `gpt-image-2.6-sunburst` included), else per image by the quality and size
the image reports. A call with an image the registry cannot price (Hugging Face, a Stable Diffusion server, an unknown
model) records no cost. An async call whose `Future` fails is recorded as an error.

---

## See Also

- [Examples](/examples/) - Working code examples
- [Multimodal Content](multimodal) - Send images to a chat model
- [Media Types](media-types) - The `MediaType` and `MediaCategory` vocabulary `ImageGenerationOptions.format` comes from
- [Data Protection](data-protection) - Where image prompts are sent
