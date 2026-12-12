package org.llm4s.agent.graph.toolloop

import org.llm4s.error.{ UnsupportedContentPartError, ValidationError }
import org.llm4s.llmconnect.model._
import org.llm4s.media.{ MediaSource, MediaType }
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.net.URI

class ToolMediaSpec extends AnyFlatSpec with Matchers {

  private def part[A](built: Result[A]): A = built.fold(e => fail(e.message), identity)

  private val chart = part(
    ContentPart.image(MediaSource.Url(URI.create("https://example.com/chart.png")), MediaType.Png)
  )
  private val photo = part(
    ContentPart.image(MediaSource.Url(URI.create("https://example.com/photo.jpg")), MediaType.Jpeg)
  )
  private val report = part(ContentPart.document(MediaSource.ProviderFile("openai", "file-1"), MediaType.Pdf))

  private val chartLabel  = "[image (url, image/png): attached in the next user message]"
  private val photoLabel  = "[image (url, image/jpeg): attached in the next user message]"
  private val reportLabel = "[document (provider file openai, application/pdf): attached in the next user message]"

  private def toolText(id: String, text: String): ToolMessage         = ToolMessage(text, ToolCallId(id))
  private def toolParts(id: String, parts: ContentPart*): ToolMessage = ToolMessage(parts.toVector, ToolCallId(id))

  private def mediaTurn(entries: (String, Seq[ContentPart])*): UserMessage =
    UserMessage(entries.toVector.flatMap { case (id, media) =>
      ContentPart.Text(s"Media returned by tool call $id:") +: media
    })

  "refusesToolMedia" should "be true for a provider refusing a part in a tool message" in {
    ToolMedia.refusesToolMedia(
      UnsupportedContentPartError(ProviderId("textonly"), "image (url, image/png)", "tool")
    ) shouldBe true
  }

  it should "be false for the same refusal in a user message" in {
    ToolMedia.refusesToolMedia(
      UnsupportedContentPartError(ProviderId("textonly"), "image (url, image/png)", "user")
    ) shouldBe false
  }

  it should "be false for any other error" in {
    ToolMedia.refusesToolMedia(ValidationError("parts", "must not be empty")) shouldBe false
  }

  "asUserTurns" should "return a conversation with no media unchanged" in {
    val conversation = Vector(
      SystemMessage("You are helpful"),
      UserMessage("Look it up"),
      AssistantMessage("Calling tools"),
      toolText("call-1", "first"),
      toolText("call-2", "second"),
      AssistantMessage("Done")
    )
    ToolMedia.asUserTurns(conversation) shouldBe conversation
  }

  it should "name the media of one result in place and follow the run with one user turn" in {
    val conversation = Vector(
      toolText("call-1", "first"),
      toolParts("call-2", ContentPart.Text("the chart"), chart),
      toolText("call-3", "third")
    )
    ToolMedia.asUserTurns(conversation) shouldBe Vector(
      toolText("call-1", "first"),
      toolText("call-2", s"the chart\n$chartLabel"),
      toolText("call-3", "third"),
      mediaTurn("call-2" -> Seq(chart))
    )
  }

  it should "put the media of every result in a run into one user turn, in call order" in {
    val conversation = Vector(
      toolParts("call-1", chart),
      toolParts("call-2", ContentPart.Text("a photo"), photo)
    )
    ToolMedia.asUserTurns(conversation) shouldBe Vector(
      toolText("call-1", chartLabel),
      toolText("call-2", s"a photo\n$photoLabel"),
      mediaTurn("call-1" -> Seq(chart), "call-2" -> Seq(photo))
    )
  }

  it should "add a user turn after each run of tool results, not one at the end" in {
    val conversation = Vector(
      toolParts("call-1", chart),
      AssistantMessage("And another"),
      toolParts("call-2", photo)
    )
    ToolMedia.asUserTurns(conversation) shouldBe Vector(
      toolText("call-1", chartLabel),
      mediaTurn("call-1" -> Seq(chart)),
      AssistantMessage("And another"),
      toolText("call-2", photoLabel),
      mediaTurn("call-2" -> Seq(photo))
    )
  }

  it should "keep the messages before, between and after the runs in place" in {
    val conversation = Vector(
      SystemMessage("You are helpful"),
      UserMessage("Draw it"),
      AssistantMessage("Calling the chart tool"),
      toolParts("call-1", ContentPart.Text("drawn"), chart),
      AssistantMessage("Here is the chart"),
      UserMessage("Thanks")
    )
    ToolMedia.asUserTurns(conversation) shouldBe Vector(
      SystemMessage("You are helpful"),
      UserMessage("Draw it"),
      AssistantMessage("Calling the chart tool"),
      toolText("call-1", s"drawn\n$chartLabel"),
      mediaTurn("call-1" -> Seq(chart)),
      AssistantMessage("Here is the chart"),
      UserMessage("Thanks")
    )
  }

  it should "name and move every part that is not text, a document included" in {
    val conversation = Vector(toolParts("call-1", ContentPart.Text("two files"), chart, report))
    ToolMedia.asUserTurns(conversation) shouldBe Vector(
      toolText("call-1", s"two files\n$chartLabel\n$reportLabel"),
      mediaTurn("call-1" -> Seq(chart, report))
    )
  }
}
