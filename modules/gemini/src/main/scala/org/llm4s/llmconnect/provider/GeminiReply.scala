package org.llm4s.llmconnect.provider

import org.llm4s.error.{ LLMError, ValidationError }
import org.llm4s.http.HttpFailures
import org.llm4s.llmconnect.model._
import org.llm4s.llmconnect.streaming._
import org.llm4s.model.ModelRegistryService
import org.llm4s.syntax.toLLMError
import org.llm4s.types.ProviderModelTypes.{ ModelName, ProviderId }
import org.llm4s.types.Result
import org.llm4s.util.BoundedJson

import java.io.{ BufferedReader, InputStream, InputStreamReader }
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.UUID
import scala.concurrent.duration.FiniteDuration
import scala.util.{ Try, Using }

/**
 * Reading a reply, for [[GeminiClient]] and [[VertexAIClient]]: the two APIs answer in one format. `service` names
 * the API in an error ("Gemini", "Vertex AI"). Auth, URLs and recording the exchange stay with each client.
 */
private[provider] object GeminiReply {

  /**
   * Reads a `streamGenerateContent?alt=sse` body to its end, or to the first chunk that fails the stream, giving
   * each chunk to `onChunk`.
   *
   * @param logLabel      the client's tag in a log line, written to its own `logger`
   * @param url           the request's URL, for a read failure
   * @param unfinishedUrl the endpoint named when the stream ends without a finish reason
   * @param finished      the client's own additions to the completion, whose `servedTier` is the last
   *                      `trafficType` a chunk named
   * @return the outcome, and the lines read, for the exchange log
   */
  def readStream(
    provider: ProviderId,
    model: ModelName,
    service: String,
    logLabel: String,
    logger: org.slf4j.Logger,
    body: InputStream,
    url: String,
    unfinishedUrl: String,
    streamTimeout: FiniteDuration,
    onChunk: StreamedChunk => Unit
  )(finished: Completion => Completion)(using ModelRegistryService): (Result[Completion], String) = {
    val accumulator = StreamingAccumulator(model)
    val messageId   = UUID.randomUUID().toString
    val rawStream   = StringBuilder()
    val signatures  = scala.collection.mutable.ArrayBuffer.empty[ThinkingBlock] // thought signatures, in order
    val citations   = scala.collection.mutable.ArrayBuffer.empty[Citation]      // grounding sources, in order
    var textLength = 0                         // characters of answer text streamed so far: where a text signature sits
    var callsSeen  = false                     // whether a function call has streamed: a STOP after one is ToolCalls
    var lastUsage  = Option.empty[TokenUsage]  // the last usage a chunk reported
    var servedTier = Option.empty[ServiceTier] // the last trafficType a chunk named (#2746)
    // a chunk nested too deeply, or a filter stop: the stream fails with it, unread past it
    var refused = Option.empty[LLMError]
    var finish  = Option.empty[String] // the last finish reason a chunk stated

    val result =
      Using(new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))) { reader =>
        Iterator.continually(reader.readLine()).takeWhile(l => l != null && refused.isEmpty).foreach { line =>
          rawStream.append(line).append('\n')
          val trimmed = line.trim
          // SSE: a `data:` line carries a JSON chunk; blank lines, `:` comments (keep-alives) and the other
          // fields are not data and are ignored
          if (trimmed.startsWith("data:")) {
            val jsonStr = trimmed.stripPrefix("data:").trim
            if (jsonStr.nonEmpty) {
              // a chunk's functionCall.args is the model's JSON, native in the envelope: one nested too
              // deeply fails the stream as the same reply fails `complete`, never parsed and sent back
              // (#1562); a data line that is not JSON at all fails the stream too (RFC 0009, open question 5)
              BoundedJson.read(jsonStr) match {
                case Right(json) if GeminiStreamEnd.streamError(json, provider).isDefined =>
                  // an error after the 200 status ends the stream with it (RFC 0009, rule 2)
                  refused = GeminiStreamEnd.streamError(json, provider)
                case Right(json) =>
                  GeminiBlocked.filtered(json, provider, textLength) match {
                    case Some(filtered) if filtered.usage.isEmpty =>
                      // the usage reported on an earlier chunk, when the filter's chunk states none
                      refused = Some(filtered.withUsage(lastUsage))
                    case Some(filtered) =>
                      // a filter stop ends the stream with its reason, as the same reply fails `complete`;
                      // the text already delivered stays delivered
                      refused = Some(filtered)
                    case None =>
                      GeminiBlocked.finishReason(json).foreach(reason => finish = Some(reason))
                      GeminiWire.streamChunk(provider, json, messageId, textLength, callsSeen) match {
                        case Left(unreadable) =>
                          // a chunk that cannot be read fails the stream, as the same reply fails `complete`
                          refused = Some(unreadable)
                        case Right(None) => ()
                        case Right(Some((parsed, chunks))) =>
                          textLength += parsed.text.length
                          callsSeen = callsSeen || parsed.calls.nonEmpty
                          signatures ++= parsed.signatures
                          chunks.foreach { chunk =>
                            accumulator.addChunk(ToolCallRules.wholeCall(chunk))
                            onChunk(chunk)
                          }
                      }
                      // grounding metadata usually arrives with the last chunk; collect it from any chunk
                      Try(json("candidates").arr.headOption).toOption.flatten
                        .foreach(candidate => citations ++= GeminiGrounding.citations(candidate))
                      // token usage, thinking and cached tokens included, when this chunk reports it
                      GeminiUsage.fromResponse(json).foreach { usage =>
                        lastUsage = Some(usage)
                        accumulator.updateUsage(usage)
                      }
                      GeminiServiceTier.trafficType(json).foreach(tier => servedTier = Some(tier))
                  }
                case Left(tooDeep @ BoundedJson.TooDeep()) =>
                  logger.warn(
                    s"[$logLabel] Stream refused: a chunk is nested more than ${BoundedJson.MaxDepth} levels deep"
                  )
                  refused = Some(tooDeep)
                case Left(unparsed) =>
                  logger.warn(s"[$logLabel] Stream refused: a data line is not JSON")
                  refused = Some(GeminiStreamEnd.unreadable(unparsed.message, provider))
              }
            }
          }
        }
      }.toEither.left
        .map(HttpFailures.streamReadError(_, url, streamTimeout))
        .flatMap(_ => refused.toLeft(()))
        // a stream whose candidate never stated a finishReason was cut off (RFC 0009, rule 1)
        .filterOrElse(
          _ => finish.isDefined,
          GeminiStreamEnd.unfinished(unfinishedUrl)
        )
        .flatMap(_ =>
          accumulator.toCompletion.map { c =>
            val cost = c.usage.flatMap(estimatedCost(provider, model, _))
            // the accumulator holds the streamed thought summary as unsigned text; the signatures go beside it
            val message = c.message.withThinking(c.message.thinking ++ signatures.toSeq)
            finished(
              c.withEstimatedCost(cost)
                .withCitations(citations.distinct.toList)
                .withMessage(message)
                .withServedTier(servedTier)
            )
          }
        )
        // an abnormal finish with nothing produced fails, decided from the whole stream as `complete` does
        .flatMap(c => GeminiBlocked.malformedCall(finish, service).toLeft(c))
        .flatMap(c => GeminiBlocked.unanswered(finish, c, service).toLeft(c))

    (result, rawStream.result())
  }

  /**
   * Recursively strip additionalProperties from a JSON schema.
   * Neither API accepts this field in a tool's `parameters`, nor the Gemini API in `responseSchema`.
   *
   * @param drop the values of `additionalProperties` to remove: by default, any
   */
  def stripAdditionalProperties(json: ujson.Value, drop: ujson.Value => Boolean = _ => true): Unit =
    json match {
      case obj: ujson.Obj =>
        // Remove additionalProperties at this level
        if (obj.value.get("additionalProperties").exists(drop)) obj.value.remove("additionalProperties")

        // Recurse into nested objects
        // objOpt and arrOpt: a malformed schema (`"properties": []`) is sent as it was, never thrown on
        obj.value.get("properties").flatMap(_.objOpt).foreach(_.values.foreach(stripAdditionalProperties(_, drop)))

        // Handle items in arrays
        obj.value.get("items").foreach(stripAdditionalProperties(_, drop))

        // Handle anyOf, oneOf, allOf
        Seq("anyOf", "oneOf", "allOf").foreach { key =>
          obj.value.get(key).flatMap(_.arrOpt).foreach(_.foreach(stripAdditionalProperties(_, drop)))
        }
      case _ => // Not an object, nothing to do
    }

  /**
   * Parse a non-streaming completion response. A `functionCall.args` is the model's own JSON and sits in the
   * envelope as a native object, so this parse is the boundary it crosses: a reply nested more than 512 levels
   * deep is refused before it is parsed, since rendering the call back on the next turn would overflow the
   * stack (#1562).
   */
  def parseCompletionResponse(provider: ProviderId, model: ModelName, service: String, responseText: String)(using
    ModelRegistryService
  ): Result[Completion] =
    BoundedJson.read(responseText).flatMap { json =>
      GeminiBlocked
        .filtered(json, provider)
        .toLeft(())
        // a function call without a name is a malformed call, on `complete` as in a stream (#3124)
        .flatMap(_ => GeminiWire.malformedReply(json).toLeft(()))
        .flatMap(_ => parseCandidate(provider, model, service, json))
        .flatMap(c => GeminiBlocked.malformedCall(GeminiBlocked.finishReason(json), service).toLeft(c))
        .flatMap(c => GeminiBlocked.unanswered(GeminiBlocked.finishReason(json), c, service).toLeft(c))
        // RFC 0009, Part 3: a call whose args are not an object, or in a reply MAX_TOKENS cut, is never run
        .flatMap(ToolCallRules.checked)
    }

  /**
   * The reply's cost. The registry's own id for Vertex AI is `vertex_ai`, and it lists some of the models Vertex AI
   * serves only under `gemini`: those take the Gemini API's price, as `VertexAIConfig` takes its context window.
   */
  private def estimatedCost(provider: ProviderId, model: ModelName, usage: TokenUsage)(using
    ModelRegistryService
  ): Option[BigDecimal] =
    if (provider == VertexAIProvider.id)
      CostEstimator
        .estimate(ProviderId("vertex_ai"), model, usage)
        .orElse(CostEstimator.estimate(GeminiProvider.id, model, usage))
    else CostEstimator.estimate(provider, model, usage)

  private def parseCandidate(provider: ProviderId, model: ModelName, service: String, json: ujson.Value)(using
    ModelRegistryService
  ): Result[Completion] =
    Try {
      val candidates = json("candidates").arr

      if (candidates.isEmpty) {
        Left(ValidationError("response", s"No candidates in $service response"))
      } else {
        val candidate = candidates.head
        val parts     = GeminiThoughtSignatures.partsOf(candidate) // none when the model wrote nothing

        // Answer text, function calls (the API doesn't provide tool call IDs: each gets a generated one), the
        // thought summary if one was requested, and the thought signatures, split by part
        val parsed      = GeminiThoughtSignatures.parse(provider, parts, 0, () => UUID.randomUUID().toString)
        val textContent = parsed.text
        val toolCalls   = parsed.calls

        val usageOpt = GeminiUsage.fromResponse(json)

        // the signatures are sealed thinking: ThinkingReplay binds them to the request in `complete`
        val thinking =
          Option.when(parsed.thought.nonEmpty)(ThinkingBlock.Text(parsed.thought)).toSeq ++ parsed.signatures
        val message = AssistantMessage(
          text = if (textContent.nonEmpty) Some(textContent) else None,
          toolCalls = toolCalls,
          thinking = thinking
        )

        val cost = usageOpt.flatMap(estimatedCost(provider, model, _))

        Right(
          Completion(
            id = UUID.randomUUID().toString,
            model = model,
            created = Instant.now(),
            message = message,
            usage = usageOpt,
            estimatedCost = cost,
            citations = GeminiGrounding.citations(candidate),
            finishReason = GeminiBlocked.mapped(GeminiBlocked.finishReason(json), toolCalls.nonEmpty),
            servedTier = GeminiServiceTier.trafficType(json)
          )
        )
      }
    }.toEither.left.map(e => e.toLLMError).flatten
}
