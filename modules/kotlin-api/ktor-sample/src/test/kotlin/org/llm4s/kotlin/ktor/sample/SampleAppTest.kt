package org.llm4s.kotlin.ktor.sample

import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import org.llm4s.javaapi.FakeLlmClient
import org.llm4s.kotlin.Llm4s as CoreLlm4s
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SampleAppTest {

    @Test
    fun `sample module streams a scripted answer as SSE`() = testApplication {
        val fake = FakeLlmClient.replying("Hello from Ktor!")
        application {
            llm4sSampleModule {
                client(CoreLlm4s.wrapClient(fake.client()))
            }
        }

        val response = client.post("/chat/stream") {
            contentType(ContentType.Application.Json)
            setBody("""{"message":"Say hi"}""")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.headers[HttpHeaders.ContentType].orEmpty().startsWith("text/event-stream"))
        assertEquals("no-cache", response.headers[HttpHeaders.CacheControl])
        val body = response.bodyAsText()
        assertTrue(body.contains("event: delta"), body)
        assertTrue(body.contains("Hello from Ktor!"), body)
        assertTrue(body.contains("event: done"), body)
        assertEquals(listOf("Say hi"), fake.prompts())
    }

    @Test
    fun `sample module answers POST chat as JSON`() = testApplication {
        val fake = FakeLlmClient.replying("Four.")
        application {
            llm4sSampleModule {
                client(CoreLlm4s.wrapClient(fake.client()))
            }
        }

        val response = client.post("/chat") {
            contentType(ContentType.Application.Json)
            setBody("""{"message":"What is 2 + 2?"}""")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.bodyAsText()
        assertTrue(body.contains(""""status":"Completed""""), body)
        assertTrue(body.contains(""""answer":"Four."""" ), body)
    }
}
