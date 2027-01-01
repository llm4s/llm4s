package org.llm4s.kotlin.ktor

import org.llm4s.agent.events.AgentEvents
import org.llm4s.javaapi.AgentStatusKind
import org.llm4s.javaapi.JAgentResult
import org.llm4s.javaapi.StreamEvents
import org.llm4s.kotlin.AgentStreamItem

/**
 * The JSON and SSE wire format shared with `llm4s-http4s` and `llm4s-zio-http`:
 *
 * - Request (both endpoints): `{"message": "..."}`.
 * - `POST /chat`: `{"threadId", "status", "answer"}`; `answer` is `null` unless `status` is `Completed`.
 * - `POST /chat/stream`: SSE frames `delta` (`{"attempt", "text"}`), `tool_call` (`{"id", "tool"}`), then one `done`
 *   (the `/chat` body) or one `error` (the error body with its `status` and optional `retryAfterSeconds`).
 */
internal object ChatProtocol {
    internal const val MissingMessageError = """the body must be a JSON object with a string "message""""
    internal const val BlankMessageError = "must not be blank"

    /** Parses [body] and returns the non-blank `"message"`, or a caller-actionable failure message. */
    fun messageOrError(body: String): Result<String> {
        val parsed = try {
            ujson.`package`.read(ujson.Readable.fromString(body), false)
        } catch (_: Throwable) {
            return Result.failure(InvalidMessageException(MissingMessageError))
        }
        val obj = parsed.objOpt()
        if (obj.isEmpty) {
            return Result.failure(InvalidMessageException(MissingMessageError))
        }
        val value = obj.get().get("message")
        if (value.isEmpty) {
            return Result.failure(InvalidMessageException(MissingMessageError))
        }
        val str = value.get().strOpt()
        if (str.isEmpty) {
            return Result.failure(InvalidMessageException(MissingMessageError))
        }
        val text = str.get()
        return if (text.isBlank()) {
            Result.failure(InvalidMessageException(BlankMessageError))
        } else {
            Result.success(text)
        }
    }

    /** Formats a `/chat` result (and a `done` SSE frame's data). */
    fun resultJson(result: JAgentResult): String {
        val answer = result.answer().map(::jsonString).orElse("null")
        return """{"threadId":${jsonString(result.threadId())},"status":${jsonString(statusName(result.status().kind()))},"answer":$answer}"""
    }

    /** Formats a `delta` SSE frame's data. */
    fun deltaJson(attempt: Int, text: String): String =
        """{"attempt":$attempt,"text":${jsonString(text)}}"""

    /** Formats a `tool_call` SSE frame's data. */
    fun toolCallJson(id: String, tool: String): String =
        """{"id":${jsonString(id)},"tool":${jsonString(tool)}}"""

    /** Formats a non-streaming error body: `{"error":{"type","message","retryable"}}`. */
    fun errorJson(failure: HttpFailure): String =
        """{"error":{"type":${jsonString(failure.errorType)},"message":${jsonString(failure.message)},"retryable":${failure.retryable}}}"""

    /** Formats an SSE `error` frame's data: [errorJson] plus `status` and optional `retryAfterSeconds`. */
    fun streamErrorJson(failure: HttpFailure): String {
        val retryAfter = failure.retryAfterSeconds?.let { ""","retryAfterSeconds":$it""" } ?: ""
        return """{"error":{"type":${jsonString(failure.errorType)},"message":${jsonString(failure.message)},"retryable":${failure.retryable}},"status":${failure.status.value}$retryAfter}"""
    }

    /** Encodes a single Server-Sent Event frame with compact single-line JSON data. */
    fun sseFrame(event: String, dataJson: String): String = "event: $event\ndata: $dataJson\n\n"

    /** Converts an [AgentStreamItem] into its SSE frame, or `null` for events that are not streamed to HTTP callers. */
    fun eventFrame(item: AgentStreamItem): String? = when (item) {
        is AgentStreamItem.Event -> {
            val delta = StreamEvents.decode(AgentEvents.TextDelta(), item.event)
            if (delta.isPresent) {
                val d = delta.get()
                sseFrame("delta", deltaJson(d.attempt(), d.text()))
            } else {
                val toolCall = StreamEvents.decode(AgentEvents.ToolCallStarted(), item.event)
                if (toolCall.isPresent) {
                    val t = toolCall.get()
                    sseFrame("tool_call", toolCallJson(t.toolCallId(), t.tool()))
                } else {
                    null
                }
            }
        }
        is AgentStreamItem.Done -> sseFrame("done", resultJson(item.result))
    }

    /** Matches Scala's `AgentStatus.productPrefix` naming so wire JSON is identical across modules. */
    internal fun statusName(kind: AgentStatusKind): String = when (kind) {
        AgentStatusKind.COMPLETED -> "Completed"
        AgentStatusKind.TRUNCATED -> "Truncated"
        AgentStatusKind.BLOCKED -> "Blocked"
        AgentStatusKind.STEP_LIMIT_REACHED -> "StepLimitReached"
        AgentStatusKind.TOKEN_LIMIT_REACHED -> "TokenLimitReached"
        AgentStatusKind.SUSPENDED -> "Suspended"
    }

    internal fun jsonString(value: String): String = buildString(value.length + 2) {
        append('"')
        for (ch in value) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) {
                    append("\\u")
                    append(ch.code.toString(16).padStart(4, '0'))
                } else {
                    append(ch)
                }
            }
        }
        append('"')
    }

    internal class InvalidMessageException(override val message: String) : RuntimeException(message)
}
