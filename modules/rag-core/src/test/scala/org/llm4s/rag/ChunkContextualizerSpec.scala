package org.llm4s.rag

import org.llm4s.chunking.{ ChunkMetadata, DocumentChunk }
import org.llm4s.error.{ ProcessingError, ValidationError }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model._
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant
import scala.collection.mutable

/** The contexts a chunk is embedded and indexed with (#4674): what the model is asked, and the window it is sent. */
class ChunkContextualizerSpec extends AnyFlatSpec with Matchers with EitherValues {

  /** Answers each call with `reply(call number)`, recording the conversations. */
  private class RecordingClient(reply: Int => Result[String]) extends LLMClient {
    val conversations: mutable.Buffer[Conversation] = mutable.Buffer.empty
    override def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] = {
      conversations += conversation
      reply(conversations.size).map(text =>
        Completion(id = "c", created = Instant.EPOCH, model = ModelName("m"), message = AssistantMessage(text))
      )
    }
    override def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] = complete(conversation, options)
    override def contextWindow: Int     = 100000
    override def reserveCompletion: Int = 1000
  }

  private def chunk(text: String, index: Int, span: Option[(Int, Int)] = None): DocumentChunk =
    DocumentChunk(text, index, span.fold(ChunkMetadata.empty)((s, e) => ChunkMetadata.empty.withOffsets(s, e)))

  private val document = "Globex annual report, 2025. Revenue grew three percent. Margins held."
  private val chunks   = Seq(chunk("Revenue grew three percent.", 0), chunk("Margins held.", 1))

  "ChunkContextualizer.llm" should "ask the model once per chunk, the document first and the same each time" in {
    val client = new RecordingClient(n => Right(s"  context $n \n"))
    val llm    = ChunkContextualizer.llm(client).value
    llm.contextualize(document, chunks).value shouldBe Seq("context 1", "context 2")
    client.conversations should have size 2
    client.conversations.map(_.messages.head) should contain only client.conversations.head.messages.head
    val system = client.conversations.head.messages(0)
    val user   = client.conversations.head.messages(1)
    system shouldBe a[SystemMessage]
    system.content should (startWith(ChunkContextualizer.DefaultInstructions).and(include(s"<document>\n$document\n")))
    user.content shouldBe "<chunk>\nRevenue grew three percent.\n</chunk>"
    client.conversations(1).messages(1).content should include("Margins held.")
  }

  it should "send the instructions it is given, and fail with the model's error" in {
    val client = new RecordingClient(n => if (n == 2) Left(ProcessingError("complete", "down")) else Right("c"))
    val llm    = ChunkContextualizer.llm(client, instructions = "Say where this is.").value
    llm.contextualize(document, chunks).left.value.message should include("down")
    client.conversations.head.messages.head.content should startWith("Say where this is.")
  }

  it should "refuse a document limit below the minimum" in {
    val client = new RecordingClient(_ => Right("c"))
    ChunkContextualizer.llm(client, maxDocumentChars = ChunkContextualizer.MinDocumentChars - 1).left.value shouldBe
      a[ValidationError]
    ChunkContextualizer.llm(client, maxDocumentChars = ChunkContextualizer.MinDocumentChars).isRight shouldBe true
  }

  "The document window" should "be the whole document when it fits, else centred on the chunk, within the document" in {
    val long = (0 until 5000).map(i => (i % 10).toString).mkString
    ChunkContextualizer.window(document, chunks.head, 1000) shouldBe document
    // centred on the chunk's span
    val middle = ChunkContextualizer.window(long, chunk("x", 3, Some((2400, 2600))), 1000)
    middle shouldBe long.substring(2000, 3000)
    // near either end it stays inside the document, at its full length
    ChunkContextualizer.window(long, chunk("x", 0, Some((0, 100))), 1000) shouldBe long.take(1000)
    ChunkContextualizer.window(long, chunk("x", 9, Some((4900, 5000))), 1000) shouldBe long.takeRight(1000)
    // a chunk without offsets: the start
    ChunkContextualizer.window(long, chunk("x", 4), 1000) shouldBe long.take(1000)
  }

  "The contexts of a document" should "be none without a contextualizer, and as many as the chunks with one" in {
    ChunkContextualizer.contexts(None, document, chunks).value shouldBe Seq("", "")
    val trimmed: ChunkContextualizer = (_, cs) => Right(cs.map(c => s" about ${c.index} "))
    ChunkContextualizer.contexts(Some(trimmed), document, chunks).value shouldBe Seq("about 0", "about 1")
    val short: ChunkContextualizer = (_, _) => Right(Seq("only one"))
    ChunkContextualizer.contexts(Some(short), document, chunks).left.value shouldBe a[ProcessingError]
    val unused: ChunkContextualizer = (_, _) => fail("called for no chunks")
    ChunkContextualizer.contexts(Some(unused), document, Seq.empty).value shouldBe empty
  }

  "A stored chunk's text" should "lose the context its metadata holds, and nothing else" in {
    val meta = Map(ChunkContextualizer.ContextKey -> "From Globex.")
    val text = ChunkContextualizer.contextualized("From Globex.", "Revenue grew.")
    text shouldBe "From Globex.\n\nRevenue grew."
    ChunkContextualizer.withoutContext(text, meta) shouldBe "Revenue grew."
    ChunkContextualizer.contextualized("", "Revenue grew.") shouldBe "Revenue grew."
    // a text that does not start with the context, or no context: unchanged
    ChunkContextualizer.withoutContext("Revenue grew.", meta) shouldBe "Revenue grew."
    ChunkContextualizer.withoutContext(text, Map.empty) shouldBe text
    ChunkContextualizer.withoutContext(text, Map(ChunkContextualizer.ContextKey -> "")) shouldBe text
  }
}
