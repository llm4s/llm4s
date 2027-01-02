package org.llm4s.agent.memory

import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model._
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.testutil.LinearTime
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant
import scala.concurrent.duration._

/** Which model replies `LLMMemoryManager.extractEntities` reads: the JSON array, whatever text is around it. */
class EntityExtractionReplySpec extends AnyFlatSpec with Matchers with EitherValues {

  final private class Replying(reply: String) extends LLMClient {
    def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] =
      Right(Completion("reply", Instant.EPOCH, ModelName("mock-model"), AssistantMessage(reply)))
    def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] = complete(conversation, options)
    def contextWindow: Int     = 4096
    def reserveCompletion: Int = 1024
  }

  private val fact = "Alice is allergic to peanuts"
  private val json = s"""[{"entity_name":"Alice","entity_type":"person","fact":"$fact"}]"""

  private val outer     = s"""[{"entity_name":"Outer","fact":"Outer context","related":$json}]"""
  private val truncated = outer.dropRight(1)

  private def extracted(reply: String): Result[Seq[String]] =
    LLMMemoryManager
      .forTesting(new Replying(reply))
      .extractEntities(fact, None)
      .flatMap(_.store.recall(MemoryFilter.entities))
      .map(_.map(_.content))

  Seq(
    "bare JSON"                        -> json,
    "a fenced reply"                   -> s"```json\n$json\n```",
    "a sentence before the JSON"       -> s"Here are the entities: $json",
    "a sentence before a fence"        -> s"Here are the entities:\n```json\n$json\n```",
    "a sentence after a fence"         -> s"```json\n$json\n```\nLet me know if you need more.",
    "a sentence after the JSON"        -> s"$json\nI found one entity.",
    "a fence labelled JSON"            -> s"```JSON\n$json\n```",
    "a citation before the JSON"       -> s"As the text says [1], these are the entities: $json",
    "several citations before a fence" -> s"See [1], [2, 3]:\n```json\n$json\n```",
    "a citation after the JSON"        -> s"$json\nSource: [1]",
    "an empty array before the JSON"   -> s"The list is not empty ([]), it is: $json",
    "a Markdown link before the JSON"  -> s"From [the chat](https://example.com): $json",
    "a stray bracket before the JSON"  -> s"From [the chat: $json",
    "a fence that is never closed"     -> s"```json\n$json",
    "another array of objects first"   -> s"""From [{"role":"user"}]: $json"""
  ).foreach { case (shape, reply) =>
    s"extractEntities given $shape" should "store the fact" in {
      extracted(reply).value.map(_.contains(fact)) shouldBe Seq(true)
    }
  }

  "extractEntities given an empty array" should "store nothing, with or without text around it" in {
    extracted("[]").value shouldBe empty
    extracted("No entities found: []").value shouldBe empty
    extracted("No entities found: [], see [1]").value shouldBe empty
  }

  "extractEntities given no entity array" should "return an error" in {
    Seq(
      "I found no entities.",
      "As the text says [1], there are none.",
      "There are none, see [1]",
      "There are none, see [1] [2]",
      """{"entities":[]}""",
      json.dropRight(5),
      s"Per [1]: ${json.dropRight(5)}"
    )
      .foreach(reply => withClue(reply)(extracted(reply).isLeft shouldBe true))
  }

  "extractEntities given entities it cannot read" should "return an error, not take an array inside them" in {
    val alice = """{"entity_name":"Alice","entity_type":"person","fact":"Alice likes tea""""
    val cut   = """,{"entity_name":"Bo"""
    Seq(
      """[{"entity_name":"Alice","entity_type":"person","fact":"Alice writes int[] arrays"}""" + cut,
      s"""[$alice,"aliases":[]}$cut""",
      s"""[$alice,"related":[{"name":"Bob"}]}$cut""",
      s"""Here is the entity: $alice,"aliases":[]}""",
      s"""The list is not empty ([]), it is: [$alice}$cut"""
    ).foreach(reply => withClue(reply)(extracted(reply).isLeft shouldBe true))
  }

  Seq(
    "bare JSON"                  -> truncated,
    "a citation before the JSON" -> s"Per [1]: $truncated",
    "a fenced reply"             -> s"```json\n$truncated\n```"
  ).foreach { case (shape, reply) =>
    s"extractEntities given a truncated outer array with a complete nested entity in $shape" should "return an error" in {
      val result = extracted(reply)
      withClue(s"$result: ")(result.isLeft shouldBe true)
    }
  }

  "extractEntities given the complete outer array" should "store the outer entity" in {
    extracted(outer).value.map(_.contains("Outer context")) shouldBe Seq(true)
  }

  "extractEntities given an array of plain values" should "store nothing, as before" in {
    Seq("[1]", """["Alice"]""", "```json\n[\"Alice\"]\n```").foreach { reply =>
      withClue(reply)(extracted(reply).value shouldBe empty)
    }
  }

  it should "read a long reply full of brackets quickly" in {
    val noise = "[1] " * 50000
    LinearTime.timed("brackets", 20.seconds)(extracted(noise + "none").isLeft shouldBe true)
  }

  "recordMessage with autoExtractEntities" should "keep the fact of a reply with text around the JSON" in {
    val stored = LLMMemoryManager(
      MemoryManagerConfig(autoExtractEntities = true),
      InMemoryStore.empty,
      new Replying(s"Here are the entities: $json")
    ).recordMessage(UserMessage(fact), "c1", None).flatMap(_.store.recall(MemoryFilter.entities))
    stored.value should have size 1
  }
}
