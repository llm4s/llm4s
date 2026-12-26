---
layout: page
title: Image Processing and Vision
description: "Resize, crop and convert images locally with llm4s-image, or ask a vision model about them from Scala: clients, operations, errors and the save path check."
search_title: "Image processing and vision in Scala with LLM4S"
parent: Media, Speech and Decisions
nav_order: 2
grand_parent: User Guide
type: guide
module: llm4s-image
---

# Image Processing and Vision
{: .no_toc }

Transform an image file on your own machine, or send it to a vision model and ask about it.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

## The module

```sbt
libraryDependencies ++= Seq(
  "org.llm4s" %% "llm4s-core"  % "{{ site.data.project.latest_release }}",
  "org.llm4s" %% "llm4s-image" % "{{ site.data.project.latest_release }}"
)
```

The package is `org.llm4s.imageprocessing`. For creating new images from a prompt, see
[Image Generation](image-generation).

`ImageProcessingClient` works on a file path:

| Method | Returns |
|--------|---------|
| `analyzeImage(imagePath, prompt)` | `Either[LLMError, ImageAnalysisResult]`; `prompt` is an optional `String` |
| `analyzeImageAsync(imagePath, prompt)` | A `Future` of the same `Either`; needs an implicit `ExecutionContext` |
| `preprocessImage(imagePath, operations)` | `Either[LLMError, ProcessedImage]` |
| `convertFormat(imagePath, targetFormat)` | `Either[LLMError, ProcessedImage]` |
| `resizeImage(imagePath, width, height, maintainAspectRatio)` | `Either[LLMError, ProcessedImage]`; the last argument defaults to `true` |

---

## Choosing a client

| Factory on `ImageProcessing` | What `analyzeImage` does |
|------------------------------|--------------------------|
| `localImageProcessor()` | Reports basic facts read from the file: dimensions, orientation, colour or greyscale, transparency. No API key |
| `visionClient(llmClient, options)` | Sends the image and prompt through any `LLMClient` whose model accepts images |
| `openAIVisionClient`, `anthropicVisionClient`, `geminiVisionClient` | Deprecated since 1.1.0: use `visionClient` ([below](#the-deprecated-bespoke-clients)) |

`preprocessImage`, `convertFormat` and `resizeImage` run locally on every client: the vision clients delegate them to
the local processor, so they make no API call.

```scala
import org.llm4s.imageprocessing.{ ImageProcessing, ImageProcessingClient, LLMVisionClient }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.CompletionOptions

def localClient(): ImageProcessingClient =
  ImageProcessing.localImageProcessor()

def visionClient(llm: LLMClient): LLMVisionClient =
  ImageProcessing.visionClient(llm, CompletionOptions().withMaxTokens(4096))
```

`visionClient` takes a client you already have, from `LLMConnect.getClient` and your configuration, so the call uses
that provider's credentials, retries and tracing, and the result reports the token usage.

---

## Local operations

This example needs no API key. It fits an image inside 512 x 512 pixels, makes it greyscale and saves it:

```scala
import org.llm4s.error.LLMError
import org.llm4s.imageprocessing.{ ImageOperation, ImageProcessing, ProcessedImage }
import java.nio.file.Paths

def makeThumbnail(inputPath: String): Either[LLMError, ProcessedImage] = {
  val processor  = ImageProcessing.localImageProcessor()
  val operations = List(ImageOperation.Resize(width = 512, height = 512), ImageOperation.Grayscale)

  for {
    thumbnail <- processor.preprocessImage(inputPath, operations)
    _         <- thumbnail.saveToFile(Paths.get("thumbnail.png"))
  } yield thumbnail
}
```

Operations run in list order, each on the result of the one before, and the first one that is refused stops the chain.
`preprocessImage` and `resizeImage` always return PNG, whatever the input format was. A `ProcessedImage` holds the
encoded bytes (`data`), `format`, `width`, `height` and `metadata`, which records the original path and the operations.

To change the format, or to resize to exact dimensions:

```scala
import org.llm4s.error.LLMError
import org.llm4s.imageprocessing.{ ImageProcessing, ProcessedImage }
import org.llm4s.media.MediaType

def convertAndResize(inputPath: String): Either[LLMError, (ProcessedImage, ProcessedImage)] = {
  val processor = ImageProcessing.localImageProcessor()

  for {
    jpeg    <- processor.convertFormat(inputPath, MediaType.Jpeg)
    resized <- processor.resizeImage(inputPath, width = 800, height = 600, maintainAspectRatio = false)
  } yield (jpeg, resized)
}
```

Both methods read the file at `inputPath`, so the resized image above is not made from the converted one.

Images are read and written with the JDK's `ImageIO`, which limits the formats:

- A `convertFormat` to `MediaType.WebP` is an `InvalidInputError`: the JDK has no WebP writer.
- The JDK has no WebP reader, so without an `ImageIO` plugin for it a WebP input to a local operation is an
  `InvalidInputError`. The vision clients still send a WebP file, which every vendor accepts.
- JPEG and BMP have no alpha channel: an image with transparency is flattened onto white before it is written.
  A writer that writes nothing is a `ProcessingError`, never a `Right` with empty `data`.
- A JPEG's EXIF orientation is applied when it is read, so a portrait phone photo is resized, cropped and saved
  upright, and `analyzeImage` reports its width and height as shown.

The local processor also implements `analyzeImage`. It does not call a model: the description is built from the
image's properties, and a prompt you pass is only appended to that text.

```scala
import org.llm4s.imageprocessing.ImageProcessing

def describeLocally(inputPath: String): Unit = {
  val processor = ImageProcessing.localImageProcessor()

  processor.analyzeImage(inputPath) match {
    case Right(analysis) => println(s"${analysis.description} (tags: ${analysis.tags.mkString(", ")})")
    case Left(error)     => println(error.message)
  }
}
```

---

## Analysing an image with a vision model

Build an `LLMClient` for a provider and a model that accepts image input, then wrap it:

```scala
import org.llm4s.error.LLMError
import org.llm4s.imageprocessing.{ ImageAnalysisResult, ImageProcessing }
import org.llm4s.llmconnect.LLMClient

def askAboutImage(llm: LLMClient, imagePath: String): Either[LLMError, ImageAnalysisResult] =
  ImageProcessing
    .visionClient(llm)
    .analyzeImage(imagePath, Some("What is in this picture? Answer in two sentences."))
```

Without a prompt, the client asks for a detailed description with the objects, text and people it sees, and tags.

What is sent:

- The file's media type is read from its bytes, not its name: a JPEG saved as `photo.png` is sent as JPEG. A file
  that is not PNG, JPEG, GIF, WebP, BMP or TIFF is an `InvalidInputError` before any request.
- PNG, JPEG, GIF and WebP are sent as they are on disk. BMP and TIFF, which the vendors refuse, are converted to PNG.
- The image travels as a `ContentPart.Image`, at most 5 MiB (`ContentPart.MaxInlineBytes`): resize a larger one first,
  save it and analyse the saved file.
- `options` (a `CompletionOptions`) is sent with every call; `maxTokens` bounds the reply.

What comes back:

| Field | What `visionClient` puts in it |
|-------|---------------------------------|
| `description` | The text of the model's reply |
| `confidence` | `None`: the model reports none |
| `tags` | Words of a fixed keyword list that the reply contains as whole words (or plurals): "street" is not "tree" |
| `objects` | Object names of a fixed list the reply contains as whole words, each with `confidence` and `boundingBox` `None` |
| `emotions` | Always empty |
| `text` | `None` from `analyzeImage`; the reply itself from `extractText` |
| `metadata` | Facts read from the local file |
| `usage` | The tokens the provider reported for the call |

Only `description` (and `usage`) come from the model; do not treat the rest as structured output.

`LLMVisionClient` has three helpers beside the `ImageProcessingClient` methods. Each makes one call with a prompt of
its own:

| Helper | Returns |
|--------|---------|
| `extractText(imagePath)` | The analysis, whose `description` and `text` are the model's transcription of the visible text, as it gave it |
| `detectObjects(imagePath)` | The `objects` found in its reply: names only, from the fixed list (person, car, dog, cat, building, tree, table, chair) |
| `generateTags(imagePath)` | The `tags` found in its reply, from the fixed keyword list |

```scala
import org.llm4s.error.LLMError
import org.llm4s.imageprocessing.ImageProcessing
import org.llm4s.llmconnect.LLMClient

def readSign(llm: LLMClient, imagePath: String): Either[LLMError, String] =
  ImageProcessing.visionClient(llm).extractText(imagePath).map(_.description)
```

`detectObjects` and `generateTags` cannot return an object or tag outside their lists, a position or a confidence;
ask the model for structured output with `completeStructured` if you need those.

`analyzeImageAsync` runs the same call in a `Future`:

```scala
import org.llm4s.imageprocessing.ImageProcessingClient
import scala.concurrent.Future

def printDescriptionLater(client: ImageProcessingClient, imagePath: String): Future[Unit] = {
  import scala.concurrent.ExecutionContext.Implicits.global

  client.analyzeImageAsync(imagePath).map(result => println(result.map(_.description)))
}
```

### The deprecated bespoke clients

`OpenAIVisionClient`, `AnthropicVisionClient` and `GeminiVisionClient`, and their factories, are deprecated since
1.1.0. They call the vendor's HTTP API themselves, so they report no usage to `CostTracker` or tracing and take only
the settings of their config class (`OpenAIVisionConfig`, `AnthropicVisionConfig`, `GeminiVisionConfig`). Until you
move, they behave as `visionClient` does for the image sent and the fields returned, and:

- The model has no default on the OpenAI and Anthropic configs and factories; pass a current one.
- `maxOutputTokens` (default 4096) bounds the reply: OpenAI's `max_completion_tokens`, Anthropic's `max_tokens`,
  Gemini's `generationConfig.maxOutputTokens`.
- `GeminiVisionConfig` takes `connectTimeout` and `requestTimeout` as `FiniteDuration`s; the whole-second
  `connectTimeoutSeconds` and `requestTimeoutSeconds` are deprecated.
- The Gemini client sends the API key in the `x-goog-api-key` header, never in the URL, and refuses a model name that
  is not a model id (letters, digits, `.`, `-`, `_`).
- The upload limit is 20 MiB, not 5.
- Their `extractText` returns the reply's text as a `String`, `detectObjects` a `List[DetectedObject]` and
  `generateTags` a `List[String]`, each found in the reply as above: object names only, with `confidence` and `boundingBox` `None`.

---

## Image operations

The cases of `ImageOperation`, as the local processor applies them:

| Operation | Effect | Refused with `InvalidInputError` when |
|-----------|--------|---------------------------------------|
| `Resize(width, height, maintainAspectRatio = true)` | Fits the image inside `width` x `height` keeping its proportions (a side is at least 1 pixel); with `false`, uses exactly that size | `width` or `height` is 0 or less, or the result is over the pixel limit |
| `Crop(x, y, width, height)` | Keeps the rectangle whose top-left corner is at `x`, `y` | The rectangle is empty or not wholly inside the image |
| `Rotate(degrees)` | Rotates about the centre and resizes the canvas to the rotated bounds; uncovered corners are black, or transparent for an image with transparency | `degrees` is not finite, or the canvas is over the pixel limit |
| `Blur(radius)` | Box blur, in time proportional to the image's size whatever the radius; the window is at least 3 x 3, even for a radius of 0 | `radius` is below 0 or above 100 |
| `Brightness(level)` | Adds `level` percent of 255 to each colour channel, clamped to 0 to 255 | `level` is outside -100 to 100 |
| `Contrast(level)` | Scales each colour channel about 128 | `level` is outside -100 to 100 |
| `Grayscale` | Converts to an 8-bit greyscale image; an image with transparency stays ARGB, grey in each colour channel | Never |
| `Normalize` | Stretches the contrast: the darkest colour channel value becomes 0 and the brightest 255, every channel scaled alike | Never |

Every operation keeps transparency: an image with an alpha channel gives one. A greyscale image (8 or 16 bits, with
or without alpha) is read with its grey values as the file stores them and a viewer shows them, so an operation that
changes nothing, such as `Brightness(0)`, leaves it as it was. `convertFormat` to JPEG, BMP or GIF, which hold 8 bits
a sample, brings a 16-bit image down to 8 first.

### Size limits

`LocalImageProcessor` reads the width and height from the file's header and refuses, with `InvalidInputError`, a file
over 50 MiB or an image over 50 million pixels before decoding it; an operation whose result would be over that pixel
count is refused too. `analyzeImage` reads only the header, so it describes any size. Set other limits with
`new LocalImageProcessor(maxPixels = ..., maxFileBytes = ...)`. `visionClient` refuses an image over 5 MiB, and the
deprecated OpenAI, Anthropic and Gemini clients one over 20 MiB. Any failure while decoding, processing or encoding, running out of memory included, is a
`Left`.

---

## Errors and the save path check

The client methods and `saveToFile` report failures as a `Left` holding an `LLMError`:

| Situation | Error |
|-----------|-------|
| The file does not exist or reading it fails | `ProcessingError` |
| The file is not an image `ImageIO` can decode (local operations), or not PNG, JPEG, GIF, WebP, BMP or TIFF (vision) | `InvalidInputError` |
| A file over the byte limit, an image over the pixel limit, an operation with invalid values, or WebP output | `InvalidInputError` |
| No `ImageIO` writer accepts the image | `ProcessingError` |
| A blank API key or model name, or a Gemini model name that is not a model id (deprecated clients) | `ConfigurationError` |
| The provider answers with a status other than 200 | `ServiceError` (from `visionClient`, the `LLMClient`'s own error) |
| A timeout, connection failure or interruption during the request | `TimeoutError`, `NetworkError` or `CancelledError` |
| The reply was cut off at the output limit | `ProcessingError` naming the limit |
| The provider refused, or its filter blocked the prompt or stopped the reply | `ContentFilteredError` |
| A reply with status 200 and no text, or a body that is not the vendor's JSON | `ServiceError` with status 200 |
| `saveToFile` is given a path that climbs out with `..` | `InvalidInputError` |
| `saveToFile` is given an existing file without `overwrite = true` | `InvalidInputError` |
| Writing the file fails, for example because the directory does not exist | `ProcessingError` |

```scala
import org.llm4s.error.{ ConfigurationError, InvalidInputError, LLMError, ProcessingError, ServiceError }

def explain(error: LLMError): String =
  error match {
    case e: InvalidInputError  => s"Rejected ${e.field}: ${e.reason}"
    case e: ConfigurationError => s"Fix the configuration: ${e.message}"
    case e: ServiceError       => s"${e.provider} answered HTTP ${e.status}: ${e.message}"
    case e: ProcessingError    => s"The ${e.operation} step failed: ${e.message}"
    case other                 => other.message
  }
```

`ProcessedImage.saveToFile` takes a `java.nio.file.Path`. It normalises the path and refuses it, with the reason
`Path traversal detected`, if the result still starts with `..`:

```scala
import org.llm4s.error.LLMError
import org.llm4s.imageprocessing.ProcessedImage
import java.nio.file.Paths

def saveOutsideWorkingDirectory(image: ProcessedImage): Either[LLMError, Unit] =
  // A Left: the normalised path is ../escaped.png
  image.saveToFile(Paths.get("out/../../escaped.png"))
```

This is not a sandbox: an absolute path is accepted and symbolic links are not resolved. If the path comes from a
user, check it against the directory you allow before calling `saveToFile`. The image is written to a temporary file
beside `path` and moved into place, so a failed write leaves no partial file; an existing file, the source image
included, is an `InvalidInputError` unless you pass `overwrite = true`.

---

## See also

- API reference: {% include api.html t="org.llm4s.imageprocessing.ImageProcessingClient" %},
  {% include api.html t="org.llm4s.imageprocessing.ImageProcessing$" %},
  {% include api.html t="org.llm4s.imageprocessing.LLMVisionClient" %},
  {% include api.html t="org.llm4s.imageprocessing.ImageOperation" %} and
  {% include api.html t="org.llm4s.imageprocessing.ProcessedImage" %}
- [Image Generation](image-generation) - Create and edit images from a prompt
- [Multimodal Content](multimodal) - Send images to a chat model
- [Media Types](media-types) - The `ImageMediaType` values `convertFormat` takes
