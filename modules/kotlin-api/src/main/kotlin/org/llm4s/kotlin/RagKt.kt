package org.llm4s.kotlin

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import org.llm4s.javaapi.JLlmClient
import org.llm4s.javaapi.JMessage
import org.llm4s.javaapi.LlmException
import org.llm4s.javaapi.LlmResult
import org.llm4s.javaapi.rag.JRag
import org.llm4s.javaapi.rag.JRagAnswer
import org.llm4s.javaapi.rag.JRagAnswerStream
import org.llm4s.javaapi.rag.JRagBuilder
import org.llm4s.javaapi.rag.JRagQueryOptions
import org.llm4s.javaapi.rag.JRagSource
import org.llm4s.javaapi.rag.JRagStreamListener
import java.util.concurrent.atomic.AtomicReference

/**
 * One event of a RAG answer streamed by [RagKt.askStream] (#2742): [Sources] once, then a [Chunk] for each piece of
 * the answer's text, then [Complete] with the whole answer. The same three events as Java's `JRagStreamListener` and
 * Reactor's `RagAnswerEvent`.
 */
sealed interface RagAnswerEvent {

    /** The chunks the answer is generated from, best match first: what [JRagAnswer.sources] will hold. */
    data class Sources(val sources: List<JRagSource>) : RagAnswerEvent

    /** The next piece of the answer's text. */
    data class Chunk(val text: String) : RagAnswerEvent

    /** The whole answer, after its last piece; the flow ends with it. */
    data class Complete(val answer: JRagAnswer) : RagAnswerEvent
}

/**
 * Kotlin coroutine wrapper around `llm4s-java-rag`'s [JRag] (#2742): [ask] as a suspend function, and [askStream] as a
 * cold [Flow] of [RagAnswerEvent]s. Build and fill the pipeline with `JRag.builder()` as the
 * [Java RAG guide](https://llm4s.org/1.1/guide/java-rag/) shows - its `llm` also takes an [LLMClientKt] - then wrap it with
 * [asKotlin]:
 *
 * ```kotlin
 * val pipeline = JRag.builder().embeddings(embeddings).llm(client).build().get()
 * pipeline.ingest(Path.of("docs")).get()
 * val rag = pipeline.asKotlin()
 * rag.askStream("How long do refunds take?").collect { event ->
 *     when (event) {
 *         is RagAnswerEvent.Sources -> println("${event.sources.size} sources")
 *         is RagAnswerEvent.Chunk -> print(event.text)
 *         is RagAnswerEvent.Complete -> println()
 *     }
 * }
 * ```
 *
 * `llm4s-java-rag` is not a dependency of `llm4s-kotlin-api`, so an application that does not use RAG gets no
 * `llm4s-rag` on its classpath: one that does declares `org.llm4s:llm4s-java-rag_3` beside it, at the same version.
 *
 * As for [LLMClientKt], the blocking calls run on [Dispatchers.IO], cancelling the caller (or the collector) cancels
 * the call, and a failure is thrown as [LLMException].
 */
class RagKt internal constructor(internal val underlying: JRag) : AutoCloseable {

    /**
     * Suspends until [question] is answered from the indexed chunks, with [history] - the conversation so far, oldest
     * first - sent to the model before them; see `JRag.ask`. Throws [LLMException] when the search or the model call
     * fails. Cancelling the caller interrupts the call.
     */
    suspend fun ask(question: String, history: List<JMessage> = emptyList()): JRagAnswer =
        asking { underlying.ask(question, history) }

    /** Answers [question] as `ask(question, history)` does, from at most [topK] chunks, at least 1. */
    suspend fun ask(question: String, topK: Int, history: List<JMessage> = emptyList()): JRagAnswer =
        asking { underlying.ask(question, topK, history) }

    /**
     * Answers [question] as `ask(question, history)` does, from the chunks [options] lets through: those its filter
     * matches and its minimum score admits, at most its `topK`.
     */
    suspend fun ask(question: String, options: JRagQueryOptions, history: List<JMessage> = emptyList()): JRagAnswer =
        asking { underlying.ask(question, options, history) }

    private suspend fun asking(call: () -> LlmResult<JRagAnswer>): JRagAnswer =
        runInterruptible(Dispatchers.IO) { call().unwrap(FAILURE) }

    /**
     * Streams the answer to [question] as a cold [Flow]: each collection searches, emits [RagAnswerEvent.Sources] before
     * the model is asked, a [RagAnswerEvent.Chunk] for each piece of the answer, then [RagAnswerEvent.Complete], and
     * ends. A refused start (a blank question, a pipeline with no chat client) or a failed search or model call throws
     * [LLMException]; a failed search emits no `Sources`.
     *
     * Cancelling the collection - its scope, a `take(n)`, a timeout - cancels the call (its thread is interrupted,
     * which is how llm4s providers are cancelled) and returns once it has ended, waiting up to 5 seconds for a
     * provider that ignores the interrupt. A slow collector holds the call up rather than losing pieces of the answer.
     */
    fun askStream(question: String, history: List<JMessage> = emptyList()): Flow<RagAnswerEvent> =
        streaming { underlying.askStream(question, history, it) }

    /** Streams the answer to [question] as `askStream(question, history)` does, from at most [topK] chunks. */
    fun askStream(question: String, topK: Int, history: List<JMessage> = emptyList()): Flow<RagAnswerEvent> =
        streaming { underlying.askStream(question, topK, history, it) }

    /** Streams the answer to [question] as `askStream(question, history)` does, from the chunks [options] lets through. */
    fun askStream(
        question: String,
        options: JRagQueryOptions,
        history: List<JMessage> = emptyList(),
    ): Flow<RagAnswerEvent> = streaming { underlying.askStream(question, options, history, it) }

    /**
     * Starts the call with a listener that hands each event to a channel - blocking the stream's own thread when the
     * channel is full - and closes it with the call's outcome, then emits what the channel receives; if delivery ends
     * without either callback (the listener failed fatally), the stream's `await()` outcome closes it. The start is not
     * cancellable, so a call is never started and forgotten. However the collection ends - `Complete`, an error, or
     * cancelled - the call is then cancelled (a no-op once it has ended), off the caller's dispatcher. As in
     * [AgentKt.stream].
     */
    private fun streaming(start: (JRagStreamListener) -> LlmResult<JRagAnswerStream>): Flow<RagAnswerEvent> = flow {
        val events = Channel<RagAnswerEvent>(Channel.BUFFERED)
        val listener = object : JRagStreamListener {
            override fun onSources(sources: List<JRagSource>) {
                events.trySendBlocking(RagAnswerEvent.Sources(sources))
            }

            override fun onChunk(text: String) {
                events.trySendBlocking(RagAnswerEvent.Chunk(text))
            }

            override fun onComplete(answer: JRagAnswer) {
                events.trySendBlocking(RagAnswerEvent.Complete(answer))
                events.close()
            }

            // a CancelledError here is a call cancelled by someone other than this collector: an error to the
            // collector, not a CancellationException its coroutine would swallow
            override fun onError(error: LlmException) {
                events.close(error.toKotlin(FAILURE, cancellation = false))
            }
        }
        // set inside the non-cancellable start: withContext can still throw on return when the collector was
        // cancelled meanwhile, and a call it started must be cancelled all the same
        val started = AtomicReference<JRagAnswerStream?>(null)
        try {
            val stream = withContext(NonCancellable + Dispatchers.IO) {
                start(listener).also { if (it.isSuccess) started.set(it.get()) }
            }.unwrap(FAILURE, cancellation = false)
            // a listener that fails fatally skips its terminal callback, so nothing would close the channel: await()
            // returns once delivery ends, and closes it if still open (a no-op after onComplete or onError)
            Thread.ofVirtual().name("llm4s-kotlin-rag-end").start {
                events.close(unterminated(stream.await()))
            }
            emitAll(events)
        } finally {
            // releases a listener blocked on a full channel nobody reads any more
            events.cancel()
            started.get()?.let { withContext(NonCancellable + Dispatchers.IO) { it.cancel() } }
        }
    }

    /**
     * What ends a flow whose listener never closed its channel, from the stream's [outcome]: its error, or - for an
     * answer whose `onComplete` failed fatally - an [LLMException] saying so, rather than a flow that ends without its
     * answer.
     */
    private fun unterminated(outcome: LlmResult<JRagAnswer>): Throwable =
        if (outcome.isSuccess) LLMException("$FAILURE: the answer was not delivered")
        else outcome.getError().toKotlin(FAILURE, cancellation = false)

    /** Closes the wrapped [JRag]: it releases its store, and leaves the clients it was built with open. */
    override fun close(): Unit = underlying.close()

    private companion object {
        const val FAILURE = "RAG answer failed"
    }
}

/**
 * Wraps this pipeline for coroutines: [RagKt.ask] as a suspend function and [RagKt.askStream] as a [Flow]. The
 * [RagKt] shares the pipeline, so closing either closes both.
 */
fun JRag.asKotlin(): RagKt = RagKt(this)

/**
 * The chat client the pipeline answers with, given as the [LLMClientKt] a Kotlin application already holds (from
 * `Llm4s.openAi { }`, `Llm4s.createDefaultClient()` and the like): the [JLlmClient] it wraps.
 */
fun JRagBuilder.llm(client: LLMClientKt): JRagBuilder = llm(client.underlying)
