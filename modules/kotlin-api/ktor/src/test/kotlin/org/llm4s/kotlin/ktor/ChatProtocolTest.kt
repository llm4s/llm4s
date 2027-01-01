package org.llm4s.kotlin.ktor

import io.ktor.http.HttpStatusCode
import org.llm4s.agent.events.AgentEvents
import org.llm4s.agent.graph.StreamEvent
import org.llm4s.javaapi.AgentStatusKind
import org.llm4s.kotlin.AgentStreamItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChatProtocolTest {

    @Test
    fun `messageOrError validates JSON objects and message field`() {
        assertEquals("hello", ChatProtocol.messageOrError("""{"message":"hello"}""").getOrThrow())
        assertEquals(
            ChatProtocol.MissingMessageError,
            ChatProtocol.messageOrError("not-json").exceptionOrNull()?.message,
        )
        assertEquals(
            ChatProtocol.MissingMessageError,
            ChatProtocol.messageOrError("""["array"]""").exceptionOrNull()?.message,
        )
        assertEquals(
            ChatProtocol.MissingMessageError,
            ChatProtocol.messageOrError("""{"other":"x"}""").exceptionOrNull()?.message,
        )
        assertEquals(
            ChatProtocol.MissingMessageError,
            ChatProtocol.messageOrError("""{"message":123}""").exceptionOrNull()?.message,
        )
        assertEquals(
            ChatProtocol.BlankMessageError,
            ChatProtocol.messageOrError("""{"message":"  \t  "}""").exceptionOrNull()?.message,
        )
    }

    @Test
    fun `jsonString escapes quotes, backslashes and control characters`() {
        val raw = "a\"b\\c\b\u000C\n\r\t\u0001é"
        assertEquals(""""a\"b\\c\b\f\n\r\t\u0001é"""", ChatProtocol.jsonString(raw))
    }

    @Test
    fun `statusName matches Scala AgentStatus productPrefix`() {
        assertEquals("Completed", ChatProtocol.statusName(AgentStatusKind.COMPLETED))
        assertEquals("Truncated", ChatProtocol.statusName(AgentStatusKind.TRUNCATED))
        assertEquals("Blocked", ChatProtocol.statusName(AgentStatusKind.BLOCKED))
        assertEquals("StepLimitReached", ChatProtocol.statusName(AgentStatusKind.STEP_LIMIT_REACHED))
        assertEquals("TokenLimitReached", ChatProtocol.statusName(AgentStatusKind.TOKEN_LIMIT_REACHED))
        assertEquals("Suspended", ChatProtocol.statusName(AgentStatusKind.SUSPENDED))
    }

    @Test
    fun `streamErrorJson includes status and optional retryAfterSeconds`() {
        val withoutRetry = HttpFailure(HttpStatusCode.BadGateway, null, "Err", "msg", false, null)
        assertEquals(
            """{"error":{"type":"Err","message":"msg","retryable":false},"status":502}""",
            ChatProtocol.streamErrorJson(withoutRetry),
        )

        val withRetry = HttpFailure(HttpStatusCode.TooManyRequests, 7L, "RateLimitError", "wait", true, null)
        assertEquals(
            """{"error":{"type":"RateLimitError","message":"wait","retryable":true},"status":429,"retryAfterSeconds":7}""",
            ChatProtocol.streamErrorJson(withRetry),
        )
    }

    @Test
    fun `eventFrame ignores unrelated live events`() {
        val event = StreamEvent.LiveGap.apply(3)
        assertNull(ChatProtocol.eventFrame(AgentStreamItem.Event(event)))
        val frame = ChatProtocol.sseFrame("delta", ChatProtocol.deltaJson(1, "hi"))
        assertTrue(frame == "event: delta\ndata: {\"attempt\":1,\"text\":\"hi\"}\n\n")
        assertEquals("""{"id":"1","tool":"calc"}""", ChatProtocol.toolCallJson("1", "calc"))
    }
}
