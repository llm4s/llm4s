package org.llm4s.kotlin.ktor

import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.ApplicationResponse
import io.ktor.server.response.respondTextWriter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.llm4s.agent.Agent
import org.llm4s.agent.graph.StreamEvent
import org.llm4s.error.AuthenticationError
import org.llm4s.error.LLMError
import org.llm4s.error.RateLimitError
import org.llm4s.javaapi.FakeLlmClient
import org.llm4s.javaapi.JGuardrails
import org.llm4s.javaapi.LlmErrorKind
import org.llm4s.kotlin.AgentStreamItem
import org.llm4s.kotlin.LLMException
import org.llm4s.kotlin.agent
import org.llm4s.kotlin.tool
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.AssistantMessage
import org.llm4s.llmconnect.model.Citation
import org.llm4s.llmconnect.model.Completion
import org.llm4s.llmconnect.model.CompletionOptions
import org.llm4s.llmconnect.model.Conversation
import org.llm4s.llmconnect.model.StreamedChunk
import org.llm4s.llmconnect.model.ToolCall
import org.llm4s.types.ProviderModelTypes
import scala.Function1
import scala.Option
import scala.jdk.javaapi.CollectionConverters
import scala.runtime.BoxedUnit
import scala.util.Either
import scala.util.Left
import scala.util.Right
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import org.llm4s.kotlin.Llm4s as CoreLlm4s

class ChatRoutesTest {

    private fun completion(text: String, calls: List<ToolCall> = emptyList()): Either<LLMError, Completion> {
        val scalaCalls = CollectionConverters.asScala(calls).toSeq()
        val message = AssistantMessage.apply(
            if (calls.isEmpty()) Option.apply(text) else Option.empty(),
            scalaCalls,
            AssistantMessage.`apply$default$3`(),
        )
        return Right(
            Completion.apply(
                "id",
                Instant.EPOCH,
                "m",
                message,
                Option.empty(),
                Option.empty(),
                CollectionConverters.asScala(listOf<Citation>()).toList(),
                Completion.`apply$default$8`(),
                Completion.`apply$default$9`(),
                Completion.`apply$default$10`(),
            ),
        )
    }

    private fun chunk(text: String): StreamedChunk =
        StreamedChunk.apply("c", Option.apply(text), Option.empty(), Option.empty(), Option.empty())

    private class ScriptedModel(
        private val onStream: (Int, (StreamedChunk) -> Unit) -> Either<LLMError, Completion>,
    ) : LLMClient {
        private val calls = AtomicInteger(0)

        override fun complete(conversation: Conversation, options: CompletionOptions): Either<LLMError, Completion> =
            onStream(calls.incrementAndGet()) {}

        override fun streamComplete(
            conversation: Conversation,
            options: CompletionOptions,
            onChunk: Function1<StreamedChunk, BoxedUnit>,
        ): Either<LLMError, Completion> = onStream(calls.incrementAndGet()) { onChunk.apply(it) }

        override fun contextWindow(): Int = 4096
        override fun reserveCompletion(): Int = 256
    }

    @Test
    fun `POST chat stream sends scripted answer as SSE frames`() = testApplication {
        val fake = FakeLlmClient.replying("Hello, SSE world!")
        application {
            install(Llm4s) {
                client(CoreLlm4s.wrapClient(fake.client()))
            }
            routing {
                llm4sChatRoutes()
            }
        }

        val response = client.post("/chat/stream") {
            contentType(ContentType.Application.Json)
            setBody("""{"message":"Hi there"}""")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.headers[HttpHeaders.ContentType].orEmpty().startsWith("text/event-stream"))
        assertEquals("no-cache", response.headers[HttpHeaders.CacheControl])
        val body = response.bodyAsText()
        assertTrue(body.contains("event: delta\ndata: {\"attempt\":1,\"text\":\"Hello, SSE world!\"}\n\n"), body)
        assertTrue(body.contains("event: done\ndata: {"), body)
        assertTrue(body.contains(""""status":"Completed""""), body)
        assertTrue(body.contains(""""answer":"Hello, SSE world!""""), body)
        assertEquals(listOf("Hi there"), fake.prompts())
    }

    @Test
    fun `POST chat stream emits tool_call event before final answer`() = testApplication {
        val args = ujson.`package`.read(ujson.Readable.fromString("""{"city":"Berlin"}"""), false)
        val model = ScriptedModel { n, emit ->
            if (n == 1) {
                completion("", calls = listOf(ToolCall.apply("call-1", "weather", args)))
            } else {
                emit(chunk("Sunny"))
                completion("Sunny")
            }
        }
        val weatherAgent = agent("weather-agent", CoreLlm4s.wrapClient(org.llm4s.javaapi.Llm4s.wrapClient(model))) {
            streaming()
            tools {
                tool("weather", "Gets weather") {
                    param<String>("city")
                    handler { "Sunny" }
                }
            }
        }.getOrThrow()

        application {
            install(Llm4s) {
                agent(weatherAgent)
            }
            routing {
                llm4sStream()
            }
        }

        val body = client.post("/chat/stream") {
            contentType(ContentType.Application.Json)
            setBody("""{"message":"Weather in Berlin?"}""")
        }.bodyAsText()

        val toolIndex = body.indexOf("""event: tool_call""")
        val deltaIndex = body.indexOf("""event: delta""")
        val doneIndex = body.indexOf("""event: done""")
        assertTrue(toolIndex >= 0, body)
        assertTrue(body.contains("""{"id":"call-1","tool":"weather"}"""), body)
        assertTrue(toolIndex < deltaIndex && deltaIndex < doneIndex, body)
    }

    @Test
    fun `POST chat stream emits caller-safe error frame on mid-stream failure and logs raw error`() = testApplication {
        val reported = mutableListOf<Throwable>()
        val model = ScriptedModel { _, emit ->
            emit(chunk("partial "))
            Left(AuthenticationError.apply("openai", "sk-secret-value"))
        }
        val failingAgent = agent("failing", CoreLlm4s.wrapClient(org.llm4s.javaapi.Llm4s.wrapClient(model))) {
            streaming()
        }.getOrThrow()

        application {
            install(Llm4s) {
                agent(failingAgent)
                onError = { reported += it }
            }
            routing {
                llm4sStream()
            }
        }

        val response = client.post("/chat/stream") {
            contentType(ContentType.Application.Json)
            setBody("""{"message":"trigger error"}""")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.bodyAsText()
        assertTrue(body.contains("event: delta\ndata: {\"attempt\":1,\"text\":\"partial \"}\n\n"), body)
        assertTrue(body.contains("event: error\ndata: "), body)
        assertTrue(body.contains(""""status":502"""), body)
        assertTrue(body.contains(ChatErrors.ProviderFailedMessage), body)
        assertFalse(body.contains("sk-secret-value"), body)
        assertFalse(body.contains("event: done"), body)
        assertEquals(1, reported.size)
        assertTrue(reported.single() is LLMException)
    }

    @Test
    fun `POST chat stream emits keep-alive comments while idle`() = testApplication {
        val model = ScriptedModel { _, emit ->
            Thread.sleep(150)
            emit(chunk("done"))
            completion("done")
        }
        val slowAgent = agent("slow", CoreLlm4s.wrapClient(org.llm4s.javaapi.Llm4s.wrapClient(model))) {
            streaming()
        }.getOrThrow()

        application {
            install(Llm4s) {
                agent(slowAgent)
                heartbeat = 30.milliseconds
            }
            routing {
                llm4sStream()
            }
        }

        val body = client.post("/chat/stream") {
            contentType(ContentType.Application.Json)
            setBody("""{"message":"wait"}""")
        }.bodyAsText()

        assertTrue(body.contains(Llm4sKtor.KeepAliveComment), body)
        assertTrue(body.contains("event: done"), body)
    }

    @Test
    fun `POST chat stream rejects invalid JSON, blank message and oversized bodies without calling model`() =
        testApplication {
            val fake = FakeLlmClient.replying("never")
            val reported = mutableListOf<Throwable>()
            application {
                install(Llm4s) {
                    client(CoreLlm4s.wrapClient(fake.client()))
                    maxBodyBytes = 32L
                    onError = { reported += it }
                }
                routing {
                    llm4sChatRoutes(basePath = "/api")
                }
            }

            val badJson = client.post("/api/chat/stream") { setBody("{not json") }
            assertEquals(HttpStatusCode.BadRequest, badJson.status)
            assertTrue(badJson.bodyAsText().contains("ValidationError"))

            val blank = client.post("/api/chat") { setBody("""{"message":"   "}""") }
            assertEquals(HttpStatusCode.BadRequest, blank.status)
            assertTrue(blank.bodyAsText().contains(ChatProtocol.BlankMessageError))

            val tooLarge = client.post("/api/chat/stream") {
                setBody("""{"message":"${"a".repeat(64)}"}""")
            }
            assertEquals(HttpStatusCode.PayloadTooLarge, tooLarge.status)
            assertTrue(tooLarge.bodyAsText().contains("PayloadTooLarge"))
            assertEquals(0, fake.callCount())
            assertEquals(2, reported.size)
        }

    @Test
    fun `POST chat returns JSON for completed and blocked turns and maps errors with Retry-After`() = testApplication {
        val fake = FakeLlmClient.builder()
            .reply("Answer")
            .failWith(LlmErrorKind.RATE_LIMIT, "slow down")
            .build()
        val guardedAgent = agent("guarded", CoreLlm4s.wrapClient(fake.client())) {
            inputGuardrails(JGuardrails.length(1, 20))
        }.getOrThrow()

        application {
            install(Llm4s) {
                agent(guardedAgent)
            }
            routing {
                llm4sChat()
            }
        }

        val ok = client.post("/chat") { setBody("""{"message":"hello"}""") }
        assertEquals(HttpStatusCode.OK, ok.status)
        assertTrue(ok.bodyAsText().contains(""""answer":"Answer""""))

        val blocked = client.post("/chat") { setBody("""{"message":"${"x".repeat(30)}"}""") }
        assertEquals(HttpStatusCode.OK, blocked.status)
        assertTrue(blocked.bodyAsText().contains(""""status":"Blocked""""))
        assertTrue(blocked.bodyAsText().contains(""""answer":null"""))

        val limited = client.post("/chat") { setBody("""{"message":"again"}""") }
        assertEquals(HttpStatusCode.TooManyRequests, limited.status)
        assertEquals("30", limited.headers[HttpHeaders.RetryAfter])
        assertTrue(limited.bodyAsText().contains(ChatErrors.RateLimitedMessage))
    }

    @Test
    fun `POST chat accepts route overrides for agent, heartbeat, maxBodyBytes and onError`() = testApplication {
        val fake = FakeLlmClient.replying("default")
        val overrideFake = FakeLlmClient.replying("override", "override")
        val overrideAgent = agent("override", CoreLlm4s.wrapClient(overrideFake.client())) { streaming() }.getOrThrow()
        val errors = mutableListOf<Throwable>()

        application {
            install(Llm4s) {
                client(CoreLlm4s.wrapClient(fake.client()))
            }
            routing {
                llm4sChat(
                    path = "/custom-chat",
                    agent = overrideAgent,
                    maxBodyBytes = 100L,
                    onError = { errors += it },
                )
                llm4sStream(
                    path = "/custom-stream",
                    agent = overrideAgent,
                    heartbeat = 1.seconds,
                    maxBodyBytes = 100L,
                    onError = { errors += it },
                )
            }
        }

        assertTrue(client.post("/custom-chat") { setBody("""{"message":"hi"}""") }.bodyAsText().contains("override"))
        assertTrue(client.post("/custom-stream") { setBody("""{"message":"hi"}""") }.bodyAsText().contains("event: done"))
        assertEquals(0, fake.callCount())
        assertEquals(2, overrideFake.callCount())
    }

    @Test
    fun `respondLlm4sSse streams a custom Flow and rejects non-positive heartbeat`() = testApplication {
        val fake = FakeLlmClient.replying("custom flow")
        val customAgent = agent("custom", CoreLlm4s.wrapClient(fake.client())) { streaming() }.getOrThrow()

        application {
            routing {
                post("/raw") {
                    call.respondLlm4sSse(customAgent.stream("t1", "hi"))
                }
                post("/bad-hb") {
                    call.respondLlm4sSse(customAgent.stream("t2", "hi"), heartbeat = Duration.ZERO)
                }
            }
        }

        val body = client.post("/raw").bodyAsText()
        assertTrue(body.contains("custom flow"), body)
        assertTrue(body.contains("event: done"), body)
        assertFailsWith<IllegalArgumentException> { client.post("/bad-hb") }
    }

    @Test
    fun `respondLlm4sSse returns cleanly when respondTextWriter finishes without suspending`() = runBlocking {
        val call = mockk<ApplicationCall>(relaxed = true)
        val response = mockk<ApplicationResponse>(relaxed = true)
        io.mockk.every { call.response } returns response
        mockkStatic("io.ktor.server.response.ApplicationResponseFunctionsJvmKt")
        try {
            coEvery {
                call.respondTextWriter(
                    contentType = any(),
                    status = any(),
                    writer = any(),
                )
            } returns Unit
            call.respondLlm4sSse(flow {})
        } finally {
            unmockkStatic("io.ktor.server.response.ApplicationResponseFunctionsJvmKt")
        }
    }

    @Test
    fun `cancelling SSE stream cancels upstream agent run`() {
        val started = CompletableDeferred<Unit>()
        val cancelled = AtomicBoolean(false)
        val upstream = flow<AgentStreamItem> {
            started.complete(Unit)
            try {
                delay(10.seconds)
            } finally {
                cancelled.set(true)
            }
        }

        val streamError = AtomicBoolean(false)
        runBlocking {
            testApplication {
                application {
                    routing {
                        post("/cancel") {
                            call.respondLlm4sSse(upstream, heartbeat = 50.milliseconds, onError = { streamError.set(true) })
                        }
                    }
                }
                coroutineScope {
                    val job = launch {
                        client.post("/cancel")
                    }
                    withTimeout(5.seconds) { started.await() }
                    job.cancel()
                    job.join()
                }
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!cancelled.get() && System.nanoTime() < deadline) Thread.yield()
            assertTrue(cancelled.get(), "upstream flow should have been cancelled when the client cancelled")
            assertFalse(streamError.get(), "client cancellation must not invoke onError")
        }
    }

    @Test
    fun `POST chat cancels cleanly when coroutine is cancelled`() = testApplication {
        val errorHandlerCalled = AtomicBoolean(false)
        val cancelledAgent = agent(
            "c",
            CoreLlm4s.wrapClient(
                FakeLlmClient.builder().failWith(LlmErrorKind.CANCELLED, "cancelled").build().client(),
            ),
        ).getOrThrow()

        application {
            install(Llm4s) {
                agent(cancelledAgent)
                onError = { errorHandlerCalled.set(true) }
            }
            routing {
                llm4sChat()
            }
        }

        val response = client.post("/chat") { setBody("""{"message":"hi"}""") }
        assertEquals(HttpStatusCode.BadGateway, response.status)
        assertTrue(errorHandlerCalled.get())
    }
}
