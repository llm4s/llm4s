package org.llm4s.kotlin.ktor

import io.ktor.server.application.DuplicatePluginException
import io.ktor.server.application.install
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import org.llm4s.javaapi.FakeLlmClient
import org.llm4s.javaapi.JLlmClient
import org.llm4s.kotlin.LLMClientKt
import org.llm4s.kotlin.LLMException
import org.llm4s.kotlin.agent
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import org.llm4s.kotlin.Llm4s as CoreLlm4s

class Llm4sPluginTest {

    @Test
    fun `factory client is exposed on application and closed once on application stop`() {
        val jClient = mockk<JLlmClient>(relaxed = true)
        val wrapped = CoreLlm4s.wrapClient(jClient)
        var captured: Llm4sInstance? = null

        testApplication {
            application {
                install(Llm4s) {
                    client { wrapped }
                }
                captured = llm4s
                routing {
                    get("/check") {
                        call.respondText(if (call.llm4s.client === wrapped) "ok" else "wrong")
                    }
                }
            }
            assertEquals("ok", client.get("/check").bodyAsText())
        }

        assertSame(wrapped, captured?.client)
        verify(exactly = 1) { jClient.close() }
    }

    @Test
    fun `caller-supplied client is not closed by default`() {
        val jClient = mockk<JLlmClient>(relaxed = true)
        val wrapped = CoreLlm4s.wrapClient(jClient)

        testApplication {
            application {
                install(Llm4s) {
                    client(wrapped)
                }
            }
            startApplication()
        }

        verify(exactly = 0) { jClient.close() }
    }

    @Test
    fun `caller-supplied client with manageLifecycle true is closed on stop`() {
        val jClient = mockk<JLlmClient>(relaxed = true)
        val wrapped = CoreLlm4s.wrapClient(jClient)

        testApplication {
            application {
                install(Llm4s) {
                    client(wrapped, manageLifecycle = true)
                }
            }
            startApplication()
        }

        verify(exactly = 1) { jClient.close() }
    }

    @Test
    fun `exception from client close is forwarded to onError without aborting shutdown`() {
        val jClient = mockk<JLlmClient>(relaxed = true)
        every { jClient.close() } throws RuntimeException("close boom")
        val reported = mutableListOf<Throwable>()

        testApplication {
            application {
                install(Llm4s) {
                    client { CoreLlm4s.wrapClient(jClient) }
                    onError = { reported += it }
                }
            }
            startApplication()
        }

        assertEquals(1, reported.size)
        assertEquals("close boom", reported.single().message)
    }

    @Test
    fun `agent factory failure closes managed client before rethrowing`() {
        val jClient = mockk<JLlmClient>(relaxed = true)
        val wrapped = CoreLlm4s.wrapClient(jClient)

        assertFailsWith<IllegalStateException> {
            testApplication {
                application {
                    install(Llm4s) {
                        client { wrapped }
                        agent { throw IllegalStateException("bad agent") }
                    }
                }
                startApplication()
            }
        }

        verify(exactly = 1) { jClient.close() }
    }

    @Test
    fun `pre-built agent skips default config loading and leaves client null`() {
        val fake = FakeLlmClient.replying("hi")
        val customAgent = agent("custom", CoreLlm4s.wrapClient(fake.client())) { streaming() }.getOrThrow()
        var captured: Llm4sInstance? = null

        testApplication {
            application {
                install(Llm4s) {
                    agent(customAgent)
                }
                captured = llm4s
            }
            startApplication()
        }

        assertNull(captured?.client)
        assertSame(customAgent, captured?.agent)
    }

    @Test
    fun `defaultClient delegates to CoreLlm4s createDefaultClient and closes on stop`() {
        val jClient = mockk<JLlmClient>(relaxed = true)
        val wrapped = CoreLlm4s.wrapClient(jClient)
        mockkObject(CoreLlm4s)
        try {
            every { CoreLlm4s.createDefaultClient() } returns wrapped
            testApplication {
                application {
                    install(Llm4s) {
                        defaultClient()
                    }
                }
                startApplication()
            }
            verify(exactly = 1) { CoreLlm4s.createDefaultClient() }
            verify(exactly = 1) { jClient.close() }
        } finally {
            unmockkObject(CoreLlm4s)
        }
    }

    @Test
    fun `installing Llm4s with no block loads default client and closes on stop`() {
        val jClient = mockk<JLlmClient>(relaxed = true)
        val wrapped = CoreLlm4s.wrapClient(jClient)
        mockkObject(CoreLlm4s)
        try {
            every { CoreLlm4s.createDefaultClient() } returns wrapped
            testApplication {
                application {
                    install(Llm4s)
                }
                startApplication()
            }
            verify(exactly = 1) { CoreLlm4s.createDefaultClient() }
            verify(exactly = 1) { jClient.close() }
        } finally {
            unmockkObject(CoreLlm4s)
        }
    }

    @Test
    fun `missing or invalid llm4s config throws LLMException on install`() {
        assertFailsWith<LLMException> {
            testApplication {
                application {
                    install(Llm4s)
                }
                startApplication()
            }
        }
    }

    @Test
    fun `installing Llm4s twice throws DuplicatePluginException`() {
        val fake = FakeLlmClient.replying("hi")
        val wrapped = CoreLlm4s.wrapClient(fake.client())

        assertFailsWith<DuplicatePluginException> {
            testApplication {
                application {
                    install(Llm4s) { client(wrapped) }
                    install(Llm4s) { client(wrapped) }
                }
                startApplication()
            }
        }
    }

    @Test
    fun `invalid heartbeat or maxBodyBytes fails fast`() {
        val wrapped = CoreLlm4s.wrapClient(FakeLlmClient.replying("hi").client())

        assertFailsWith<IllegalArgumentException> {
            testApplication {
                application {
                    install(Llm4s) {
                        client(wrapped)
                        heartbeat = Duration.ZERO
                    }
                }
                startApplication()
            }
        }

        assertFailsWith<IllegalArgumentException> {
            testApplication {
                application {
                    install(Llm4s) {
                        client(wrapped)
                        maxBodyBytes = 0L
                    }
                }
                startApplication()
            }
        }
    }

    @Test
    fun `accessing application llm4s without installing throws IllegalStateException`() {
        assertFailsWith<IllegalStateException> {
            testApplication {
                application {
                    llm4s
                }
                startApplication()
            }
        }
    }

    @Test
    fun `custom agent factory receives the installed client`() {
        val fake = FakeLlmClient.replying("ok")
        val wrapped = CoreLlm4s.wrapClient(fake.client())
        val calls = AtomicInteger(0)

        testApplication {
            application {
                install(Llm4s) {
                    client(wrapped)
                    heartbeat = 5.seconds
                    agent { c: LLMClientKt ->
                        calls.incrementAndGet()
                        agent("custom", c) { streaming() }.getOrThrow()
                    }
                }
            }
            startApplication()
        }

        assertEquals(1, calls.get())
    }

    @Test
    fun `logToStderr prints the error class and message`() {
        val original = System.err
        val buffer = ByteArrayOutputStream()
        try {
            System.setErr(PrintStream(buffer))
            Llm4sKtor.logToStderr(IllegalStateException("boom"))
        } finally {
            System.setErr(original)
        }
        val text = buffer.toString()
        assertTrue(text.contains("llm4s-ktor: IllegalStateException: boom"), text)
    }
}
