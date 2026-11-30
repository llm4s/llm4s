package org.llm4s.kotlin

import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.llm4s.error.CancelledError
import org.llm4s.error.LLMError
import org.llm4s.error.ServiceError
import org.llm4s.error.ValidationError
import org.llm4s.javaapi.FakeLlmClient
import org.llm4s.javaapi.JMessage
import org.llm4s.javaapi.LlmException
import org.llm4s.javaapi.LlmResult
import org.llm4s.javaapi.rag.JRag
import org.llm4s.javaapi.rag.JRagAnswer
import org.llm4s.javaapi.rag.JRagAnswerStream
import org.llm4s.javaapi.rag.JRagQueryOptions
import org.llm4s.javaapi.rag.JRagSource
import org.llm4s.javaapi.rag.JRagStreamListener
import org.llm4s.llmconnect.EmbeddingClient
import org.llm4s.llmconnect.config.EmbeddingModelConfig
import org.llm4s.llmconnect.model.EmbeddingRequest
import org.llm4s.llmconnect.model.EmbeddingResponse
import org.llm4s.model.ModelMetadata
import scala.Option
import scala.jdk.javaapi.CollectionConverters.asJava
import scala.jdk.javaapi.CollectionConverters.asScala
import scala.util.Either
import scala.util.Right
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * [RagKt] (#2742): `ask` and `askStream` over a real in-memory [JRag] with a word-count embedder and a scripted model,
 * then the adapter itself over a mocked one - which overload each call reaches, the order of the events, errors,
 * cancellation, and a listener that never hears the end.
 */
class RagKtTest {

    // ---- a real pipeline: no key, no network -----------------------------------------------

    private val vocabulary = listOf("refunds", "days", "shipping", "orders", "weeks")

    /** How often each word of [vocabulary] occurs in a text: texts sharing words point the same way. */
    private fun wordVectors(request: EmbeddingRequest): Either<LLMError, EmbeddingResponse> {
        val vectors = asJava(request.input()).map { text ->
            val words = text.lowercase().split(Regex("[^a-z]+"))
            asScala(vocabulary.map { w -> words.count { it == w }.toDouble() as Any }).toSeq()
        }
        return Right(
            EmbeddingResponse.apply(
                asScala(vectors).toSeq(),
                scala.collection.immutable.`Map$`.`MODULE$`.empty<String, String>(),
                Option.empty(),
                Option.empty(),
                Option.empty(),
            ),
        )
    }

    private fun realRag(model: FakeLlmClient): RagKt {
        val registry = org.llm4s.model.`ModelRegistryService$`.`MODULE$`.fromModels(asScala(listOf<ModelMetadata>()))
        val embeddings = org.llm4s.javaapi.Llm4s.wrapEmbeddingClient(
            EmbeddingClient.apply(RecordingEmbedder(::wordVectors), registry),
            EmbeddingModelConfig.apply("word-count", vocabulary.size),
        )
        // an LLMClientKt, as a Kotlin application holds one: JRagBuilder.llm(LLMClientKt)
        val rag = JRag.builder().embeddings(embeddings).llm(Llm4s.wrapClient(model.client())).build().get()
        rag.ingestText("Refunds are paid within five days of the return arriving.", "refunds").get()
        rag.ingestText("Shipping takes two weeks for international orders.", "shipping").get()
        return rag.asKotlin()
    }

    @Test
    fun `ask answers from the indexed chunk that matches, and names it as a source`() = runBlocking<Unit> {
        val model = FakeLlmClient.replying("Within five days.")
        realRag(model).use { rag ->
            val answer = rag.ask("How many days do refunds take?", topK = 1)

            assertEquals("Within five days.", answer.answer())
            assertEquals(listOf("refunds"), answer.sources().map { it.documentId() })
            assertTrue(model.lastPrompt().get().contains("Refunds are paid within five days"), model.prompts().toString())
        }
    }

    @Test
    fun `askStream emits the sources, the answer's text, then the whole answer`() = runBlocking<Unit> {
        realRag(FakeLlmClient.replying("Within five days.")).use { rag ->
            val events = rag.askStream("How many days do refunds take?", topK = 1).toList()

            val sources = assertIs<RagAnswerEvent.Sources>(events.first())
            assertEquals(listOf("refunds"), sources.sources.map { it.documentId() })
            assertEquals("Within five days.", events.filterIsInstance<RagAnswerEvent.Chunk>().joinToString("") { it.text })
            val complete = assertIs<RagAnswerEvent.Complete>(events.last())
            assertEquals("Within five days.", complete.answer.answer())
            assertEquals(sources.sources, complete.answer.sources())
        }
    }

    // ---- the adapter, over a mocked pipeline -------------------------------------------------

    private val jRag = mockk<JRag>()
    private val rag = jRag.asKotlin()
    private val answer = mockk<JRagAnswer>()
    private val source = mockk<JRagSource>()
    private val history = listOf(JMessage.user("Which plans do you sell?"), JMessage.assistant("Basic and Pro."))
    private val options = JRagQueryOptions.defaults().topK(2)

    private fun error(e: LLMError): LlmException = LlmResult.failure<Any>(e).getError()

    @Test
    fun `asKotlin wraps the pipeline it is called on, and close closes it`() {
        every { jRag.close() } just runs
        assertSame(jRag, rag.underlying)
        rag.close()
        verify(exactly = 1) { jRag.close() }
    }

    @Test
    fun `each ask overload reaches the JRag overload with its question, topK or options, and history`() = runBlocking<Unit> {
        // a different answer from each overload, so a call that reached the wrong one returns the wrong answer
        val answers = List(5) { mockk<JRagAnswer>() }
        every { jRag.ask("q", emptyList<JMessage>()) } returns LlmResult.success(answers[0])
        every { jRag.ask("q", history) } returns LlmResult.success(answers[1])
        every { jRag.ask("q", 3, history) } returns LlmResult.success(answers[2])
        every { jRag.ask("q", options, history) } returns LlmResult.success(answers[3])
        every { jRag.ask("q", options, emptyList<JMessage>()) } returns LlmResult.success(answers[4])

        assertSame(answers[0], rag.ask("q"))
        assertSame(answers[1], rag.ask("q", history))
        assertSame(answers[2], rag.ask("q", 3, history))
        assertSame(answers[3], rag.ask("q", options, history))
        assertSame(answers[4], rag.ask("q", options))
    }

    @Test
    fun `a failed ask throws LLMException with the facade's error, and a cancelled one CancellationException`() = runBlocking<Unit> {
        every { jRag.ask("bad", emptyList<JMessage>()) } returns LlmResult.failure(ValidationError.apply("question", "is blank"))
        every { jRag.ask("stopped", emptyList<JMessage>()) } returns
            LlmResult.failure(CancelledError.apply("rag.ask", Option.empty()))

        val thrown = assertFailsWith<LLMException> { rag.ask("bad") }
        assertIs<ValidationError>(assertIs<LlmException>(thrown.cause).error())
        assertFailsWith<CancellationException> { rag.ask("stopped") }
    }

    @Test
    fun `cancelling a caller waiting on ask interrupts the blocking call`() = runBlocking<Unit> {
        val started = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        every { jRag.ask("q", emptyList<JMessage>()) } answers {
            started.countDown()
            try {
                Thread.sleep(30_000)
            } catch (e: InterruptedException) {
                interrupted.countDown()
            }
            LlmResult.success(answer)
        }

        val job = launch(Dispatchers.Default) { rag.ask("q") }
        assertTrue(started.await(10, TimeUnit.SECONDS))
        job.cancelAndJoin()
        assertTrue(interrupted.await(10, TimeUnit.SECONDS), "cancelling the caller did not interrupt JRag.ask")
    }

    @Test
    fun `a slow collector receives every piece - the call waits for it rather than dropping any`() = runBlocking<Unit> {
        val fake = FakeStream()
        val pieces = (1..300).map { "piece $it " }
        // delivered from a thread of its own, as JRagAnswerStream's worker does, so a full channel blocks it, not the start
        streams(fake) { listener ->
            Thread.ofVirtual().start {
                listener.onSources(listOf(source))
                pieces.forEach { listener.onChunk(it) }
                listener.onComplete(answer)
                fake.finish()
            }
        }

        val chunks = mutableListOf<String>()
        rag.askStream("q").collect { event ->
            // slower than the producer, so the buffer fills
            if (event is RagAnswerEvent.Chunk) {
                if (chunks.isEmpty()) delay(200)
                chunks += event.text
            }
        }
        assertEquals(pieces, chunks)
    }

    /** A stream whose `await()` blocks until `cancel()` or [finish], then returns [outcome]. */
    private inner class FakeStream(var outcome: LlmResult<JRagAnswer> = LlmResult.success(answer)) {
        val done = CountDownLatch(1)
        val stream = mockk<JRagAnswerStream>()

        init {
            every { stream.await() } answers {
                done.await(10, TimeUnit.SECONDS)
                outcome
            }
            every { stream.cancel() } answers { done.countDown() }
        }

        fun finish() = done.countDown()
    }

    /** Makes `askStream("q")` call [deliver] with its listener, then return [fake]'s stream. */
    private fun streams(fake: FakeStream, deliver: (JRagStreamListener) -> Unit) {
        val listener = slot<JRagStreamListener>()
        every { jRag.askStream("q", emptyList<JMessage>(), capture(listener)) } answers {
            deliver(listener.captured)
            LlmResult.success(fake.stream)
        }
    }

    private fun JRagStreamListener.answers(vararg pieces: String) {
        onSources(listOf(source))
        pieces.forEach { onChunk(it) }
        onComplete(answer)
    }

    @Test
    fun `each askStream overload reaches the JRag overload and emits Sources, each Chunk, then Complete`() = runBlocking<Unit> {
        val fake = FakeStream()
        val listener = slot<JRagStreamListener>()
        // a different first piece from each overload, so a call that reached the wrong one streams the wrong text
        fun answering(label: String): LlmResult<JRagAnswerStream> {
            listener.captured.answers(label, "is 5.")
            return LlmResult.success(fake.stream)
        }
        every { jRag.askStream("q", emptyList<JMessage>(), capture(listener)) } answers { answering("plain") }
        every { jRag.askStream("q", history, capture(listener)) } answers { answering("history") }
        every { jRag.askStream("q", 3, history, capture(listener)) } answers { answering("topK") }
        every { jRag.askStream("q", options, history, capture(listener)) } answers { answering("options") }
        every { jRag.askStream("q", options, emptyList<JMessage>(), capture(listener)) } answers { answering("options only") }
        fun expected(label: String) = listOf(
            RagAnswerEvent.Sources(listOf(source)),
            RagAnswerEvent.Chunk(label),
            RagAnswerEvent.Chunk("is 5."),
            RagAnswerEvent.Complete(answer),
        )

        assertEquals(expected("plain"), rag.askStream("q").toList())
        assertEquals(expected("history"), rag.askStream("q", history).toList())
        assertEquals(expected("topK"), rag.askStream("q", 3, history).toList())
        assertEquals(expected("options"), rag.askStream("q", options, history).toList())
        assertEquals(expected("options only"), rag.askStream("q", options).toList())
    }

    @Test
    fun `askStream is cold - nothing is asked until it is collected`() = runBlocking<Unit> {
        streams(FakeStream()) { it.answers("x") }
        val flow = rag.askStream("q")
        verify(exactly = 0) { jRag.askStream(any<String>(), any<List<JMessage>>(), any()) }
        flow.toList()
        verify(exactly = 1) { jRag.askStream("q", emptyList<JMessage>(), any()) }
    }

    @Test
    fun `a refused start throws LLMException and leaves nothing to cancel`() = runBlocking<Unit> {
        every { jRag.askStream("", emptyList<JMessage>(), any()) } returns
            LlmResult.failure(ValidationError.apply("question", "is blank"))

        val thrown = assertFailsWith<LLMException> { rag.askStream("").toList() }
        assertIs<ValidationError>(assertIs<LlmException>(thrown.cause).error())
    }

    @Test
    fun `a failed call throws LLMException after the events delivered before it`() = runBlocking<Unit> {
        val fake = FakeStream()
        streams(fake) {
            it.onSources(listOf(source))
            it.onChunk("partial")
            it.onError(error(ServiceError.apply(503, "fake", "overloaded")))
        }
        val seen = mutableListOf<RagAnswerEvent>()

        val thrown = assertFailsWith<LLMException> { rag.askStream("q").collect { seen += it } }
        assertEquals(listOf(RagAnswerEvent.Sources(listOf(source)), RagAnswerEvent.Chunk("partial")), seen)
        assertIs<ServiceError>(assertIs<LlmException>(thrown.cause).error())
    }

    @Test
    fun `a call cancelled by someone else is an error to the collector, not a cancellation it would swallow`() = runBlocking<Unit> {
        streams(FakeStream()) { it.onError(error(CancelledError.apply("rag.stream", Option.empty()))) }

        val thrown = assertFailsWith<LLMException> { rag.askStream("q").toList() }
        assertIs<CancelledError>(assertIs<LlmException>(thrown.cause).error())
    }

    @Test
    fun `cancelling the collection cancels the call`() = runBlocking<Unit> {
        val fake = FakeStream(LlmResult.failure(CancelledError.apply("rag.stream", Option.empty())))
        streams(fake) { it.onSources(listOf(source)) }

        assertEquals(listOf<RagAnswerEvent>(RagAnswerEvent.Sources(listOf(source))), rag.askStream("q").take(1).toList())
        verify(exactly = 1) { fake.stream.cancel() }
    }

    @Test
    fun `a collector cancelled while the call is starting still cancels the call once it has started`() = runBlocking<Unit> {
        val fake = FakeStream()
        val starting = CountDownLatch(1)
        val release = CountDownLatch(1)
        every { jRag.askStream("q", emptyList<JMessage>(), any()) } answers {
            starting.countDown()
            release.await(10, TimeUnit.SECONDS)
            LlmResult.success(fake.stream)
        }
        val seen = mutableListOf<RagAnswerEvent>()

        val job = launch(Dispatchers.Default) { rag.askStream("q").collect { seen += it } }
        assertTrue(starting.await(10, TimeUnit.SECONDS))
        job.cancel()           // while JRag.askStream is still starting the call
        release.countDown()    // the start then returns a running stream
        job.join()

        assertTrue(job.isCancelled)
        assertEquals(emptyList(), seen)
        verify(exactly = 1) { fake.stream.cancel() }
    }

    @Test
    fun `a listener that never hears the end is closed by the call's outcome`() = runBlocking<Unit> {
        // bounded, so a flow left open fails the test rather than hanging it
        withTimeout(30_000) { neverHearsTheEnd() }
    }

    private suspend fun neverHearsTheEnd() {
        val failed = FakeStream(LlmResult.failure(ServiceError.apply(500, "fake", "boom")))
        streams(failed) { failed.finish() }
        val thrown = assertFailsWith<LLMException> { rag.askStream("q").toList() }
        assertIs<ServiceError>(assertIs<LlmException>(thrown.cause).error())

        // the call succeeded, but onComplete never reached the flow: an error, not a flow that ends without its answer
        val succeeded = FakeStream()
        streams(succeeded) { succeeded.finish() }
        val undelivered = assertFailsWith<LLMException> { rag.askStream("q").toList() }
        assertTrue(undelivered.message!!.contains("the answer was not delivered"), undelivered.message)
    }
}
