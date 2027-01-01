package org.llm4s.kotlin.ktor

import io.ktor.http.CacheControl
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.cacheControl
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.response.respondTextWriter
import io.ktor.server.routing.Route
import io.ktor.server.routing.Routing
import io.ktor.server.routing.post
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.llm4s.kotlin.AgentKt
import org.llm4s.kotlin.AgentStreamItem
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.UUID
import kotlin.time.Duration

/**
 * Mounts both `POST <basePath>/chat` and `POST <basePath>/chat/stream` using the installed [Llm4s] plugin.
 *
 * Neither route authenticates callers and each request starts a new thread. Mount behind your application's own
 * authentication and rate limiting.
 */
fun Routing.llm4sChatRoutes(
    basePath: String = "",
    agent: AgentKt? = null,
    heartbeat: Duration? = null,
    maxBodyBytes: Long? = null,
    onError: ((Throwable) -> Unit)? = null,
) {
    val prefix = basePath.trimEnd('/')
    llm4sChat(path = "$prefix/chat", agent = agent, maxBodyBytes = maxBodyBytes, onError = onError)
    llm4sStream(
        path = "$prefix/chat/stream",
        agent = agent,
        heartbeat = heartbeat,
        maxBodyBytes = maxBodyBytes,
        onError = onError,
    )
}

/**
 * Mounts a `POST` route that runs one agent turn and answers `{"threadId", "status", "answer"}` JSON, or the mapped
 * error status (with `Retry-After` when applicable).
 *
 * Request body: `{"message": "..."}`. Invalid JSON or a blank message returns `400`; bodies larger than
 * `maxBodyBytes` return `413 PayloadTooLarge`.
 */
fun Route.llm4sChat(
    path: String = "/chat",
    agent: AgentKt? = null,
    maxBodyBytes: Long? = null,
    onError: ((Throwable) -> Unit)? = null,
) {
    post(path) {
        val instance = call.llm4s
        val resolvedAgent = agent ?: instance.agent
        val limit = maxBodyBytes ?: instance.maxBodyBytes
        val errorHandler = onError ?: instance.onError
        val message = call.readChatMessage(limit, errorHandler) ?: return@post
        try {
            val result = resolvedAgent.run(message)
            call.respondText(ChatProtocol.resultJson(result), ContentType.Application.Json, HttpStatusCode.OK)
        } catch (failure: Throwable) {
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            call.respondFailure(ChatErrors.ofRun(failure), failure, errorHandler)
        }
    }
}

/**
 * Mounts a `POST` route that streams an agent turn as Server-Sent Events (`text/event-stream`) from
 * [AgentKt.stream].
 *
 * Request body: `{"message": "..."}`. Once accepted, the status is `200` with `Cache-Control: no-cache`, and the
 * stream emits `delta` (`{"attempt", "text"}`), `tool_call` (`{"id", "tool"}`), then one `done` (the `/chat` JSON)
 * or one `error` event (carrying the error body, `status`, and optional `retryAfterSeconds`). Idle streams emit a
 * `: keep-alive` comment every `heartbeat`. Client disconnection cancels the upstream flow and underlying agent run.
 */
fun Route.llm4sStream(
    path: String = "/chat/stream",
    agent: AgentKt? = null,
    heartbeat: Duration? = null,
    maxBodyBytes: Long? = null,
    onError: ((Throwable) -> Unit)? = null,
) {
    post(path) {
        val instance = call.llm4s
        val resolvedAgent = agent ?: instance.agent
        val limit = maxBodyBytes ?: instance.maxBodyBytes
        val interval = heartbeat ?: instance.heartbeat
        val errorHandler = onError ?: instance.onError
        val message = call.readChatMessage(limit, errorHandler) ?: return@post
        val items = resolvedAgent.stream(UUID.randomUUID().toString(), message)
        call.respondLlm4sSse(items, heartbeat = interval, onError = errorHandler)
    }
}

/**
 * Streams any [Flow] of [AgentStreamItem]s as Server-Sent Events (`text/event-stream`) with `Cache-Control: no-cache`.
 *
 * Frames follow the same wire format as `llm4s-http4s` and `llm4s-zio-http`: `delta`, `tool_call`, and a terminal
 * `done` or `error` event, plus a `: keep-alive` comment every [heartbeat]. A failure emitted by [items] invokes
 * [onError] and writes a single caller-safe `error` frame without exposing internal error text. Coroutine cancellation
 * (client disconnect) propagates immediately and cancels [items] without writing an `error` frame.
 */
suspend fun ApplicationCall.respondLlm4sSse(
    items: Flow<AgentStreamItem>,
    heartbeat: Duration = Llm4sKtor.DefaultHeartbeat,
    onError: (Throwable) -> Unit = Llm4sKtor.logToStderr,
) {
    require(heartbeat.isPositive()) { "heartbeat must be positive" }
    response.cacheControl(CacheControl.NoCache(null))
    respondTextWriter(contentType = ContentType.Text.EventStream) {
        val writer = this
        val mutex = Mutex()
        suspend fun send(frame: String) {
            mutex.withLock {
                writer.write(frame)
                writer.flush()
            }
        }
        coroutineScope {
            val keepAlive = launch {
                while (true) {
                    delay(heartbeat)
                    send(Llm4sKtor.KeepAliveComment)
                }
            }
            try {
                items
                    .catch { failure ->
                        onError(failure)
                        val mapped = ChatErrors.ofRun(failure)
                        send(ChatProtocol.sseFrame("error", ChatProtocol.streamErrorJson(mapped)))
                    }
                    .collect { item ->
                        ChatProtocol.eventFrame(item)?.let { send(it) }
                    }
            } finally {
                keepAlive.cancel()
            }
        }
    }
}

private suspend fun ApplicationCall.readChatMessage(
    maxBodyBytes: Long,
    onError: (Throwable) -> Unit,
): String? {
    val body = readBoundedBody(maxBodyBytes) ?: run {
        respondText(
            ChatProtocol.errorJson(ChatErrors.tooLarge(maxBodyBytes)),
            ContentType.Application.Json,
            HttpStatusCode.PayloadTooLarge,
        )
        return null
    }
    val parsed = ChatProtocol.messageOrError(body)
    if (parsed.isSuccess) return parsed.getOrThrow()
    val cause = parsed.exceptionOrNull()!!
    respondFailure(ChatErrors.ofRequest(cause.message!!), cause, onError)
    return null
}

private suspend fun ApplicationCall.readBoundedBody(maxBodyBytes: Long): String? {
    val channel = receiveChannel()
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    var total = 0L
    while (true) {
        val read = channel.readAvailable(buffer, 0, buffer.size)
        if (read == -1) break
        total += read
        if (total > maxBodyBytes) return null
        out.write(buffer, 0, read)
    }
    return out.toString(StandardCharsets.UTF_8)
}

private suspend fun ApplicationCall.respondFailure(
    failure: HttpFailure,
    error: Throwable,
    onError: (Throwable) -> Unit,
) {
    onError(error)
    failure.retryAfterSeconds?.let { response.header(HttpHeaders.RetryAfter, it.toString()) }
    respondText(ChatProtocol.errorJson(failure), ContentType.Application.Json, failure.status)
}
