package org.llm4s.imageprocessing.provider.geminiclient

import org.llm4s.media.ImageMediaType

/**
 * Serialises the Gemini generateContent request body for vision calls.
 *
 * Gemini's multimodal API wraps parts inside a `contents` array:
 * {{{
 *   {
 *     "contents": [{
 *       "parts": [
 *         {"text": "<prompt>"},
 *         {"inlineData": {"mimeType": "image/png", "data": "<base64>"}}
 *       ]
 *     }],
 *     "generationConfig": {"maxOutputTokens": 4096}
 *   }
 * }}}
 */
private[geminiclient] object GeminiRequestBody {

  /**
   * Serialises a single-turn vision request to a JSON string.
   *
   * @param prompt       The text prompt accompanying the image.
   * @param base64Image  Base64-encoded image bytes (no data-URI prefix).
   * @param mediaType    MIME type of the image.
   * @param maxOutputTokens the reply limit, `generationConfig.maxOutputTokens`.
   * @return             A JSON string ready to POST to the Gemini generateContent endpoint.
   */
  def serialize(prompt: String, base64Image: String, mediaType: ImageMediaType, maxOutputTokens: Int): String = {
    val textPart = ujson.Obj("text" -> prompt)
    val imagePart = ujson.Obj(
      "inlineData" -> ujson.Obj(
        "mimeType" -> mediaType.mimeType,
        "data"     -> base64Image
      )
    )
    val body = ujson.Obj(
      "contents" -> ujson.Arr(
        ujson.Obj("parts" -> ujson.Arr(textPart, imagePart))
      ),
      "generationConfig" -> ujson.Obj("maxOutputTokens" -> maxOutputTokens)
    )
    ujson.write(body)
  }
}
