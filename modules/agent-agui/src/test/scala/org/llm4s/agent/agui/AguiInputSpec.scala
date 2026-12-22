package org.llm4s.agent.agui

import org.llm4s.agent.graph.ThreadId
import org.llm4s.agent.graph.tool.{ ClientToolResult, ToolContent }
import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.model.*
import org.llm4s.media.{ MediaSource, MediaType }
import org.llm4s.testutil.LinearTime
import org.scalatest.{ EitherValues, LoneElement, OptionValues }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.net.URI
import scala.concurrent.duration.*

/**
 * Slice U2 of #2451: `AguiInput.parse`, a `RunAgentInput` (AG-UI 1.0 schema, `#/$defs/RunAgentInput`) as llm4s takes
 * it (design, decision 7 and settled point 3). Expected values come from the schema and the design, not the code.
 */
class AguiInputSpec extends AnyFlatSpec with Matchers with EitherValues with OptionValues with LoneElement {

  private def body(messages: ujson.Value*)(extra: (String, ujson.Value)*): ujson.Obj =
    val o = ujson.Obj("threadId" -> "t1", "runId" -> "run-1", "messages" -> ujson.Arr(messages*))
    extra.foreach((k, v) => o(k) = v)
    o

  private def user(text: String, id: String = "u"): ujson.Obj =
    ujson.Obj("id" -> id, "role" -> "user", "content" -> text)

  private def parsed(json: ujson.Value): AguiInput = AguiInput.parse(json).value

  "AguiInput.parse" should "take threadId, runId and the trailing user message" in {
    val in = parsed(body(user("hello"))())
    in.threadId shouldBe ThreadId("t1")
    in.runId shouldBe "run-1"
    in.message shouldBe Some(UserMessage("hello"))
    in.seed shouldBe empty
    in.resume shouldBe empty
    in.ignored shouldBe empty
    in.protocolVersion shouldBe None
  }

  it should "refuse a body missing threadId, runId or messages, or of the wrong shape, with a ValidationError" in {
    for missing <- Seq("threadId", "runId", "messages") do
      val o = body(user("hi"))()
      o.value.remove(missing)
      AguiInput.parse(o).left.value shouldBe a[ValidationError]
    AguiInput.parse(ujson.Arr()).left.value shouldBe a[ValidationError]
    AguiInput.parse(body()("messages" -> ujson.Obj())).left.value shouldBe a[ValidationError]
    AguiInput.parse(ujson.Obj("threadId" -> 1, "runId" -> "r", "messages" -> ujson.Arr())).left.value shouldBe
      a[ValidationError]
    AguiInput.parse("{not json").left.value shouldBe a[ValidationError]
  }

  it should "parse a body given as text" in {
    AguiInput.parse(ujson.write(body(user("hi"))())).value.message shouldBe Some(UserMessage("hi"))
  }

  it should "keep the runId and protocolVersion as sent, for the run to check" in {
    val in = parsed(
      ujson.Obj("threadId" -> "t1", "runId" -> "not valid!", "protocolVersion" -> "2.0", "messages" -> ujson.Arr())
    )
    in.runId shouldBe "not valid!"
    in.protocolVersion shouldBe Some("2.0")
  }

  it should "take no message when the trailing one is not a user message, or there is none" in {
    parsed(body()()).message shouldBe None
    parsed(
      body(user("q"), ujson.Obj("id" -> "a", "role" -> "assistant", "content" -> "answer"))()
    ).message shouldBe None
  }

  it should "seed from the earlier user, assistant (text and tool calls) and tool messages, in order" in {
    val in = parsed(
      body(
        user("first"),
        ujson.Obj(
          "id"      -> "a1",
          "role"    -> "assistant",
          "content" -> "looking",
          "toolCalls" -> ujson.Arr(
            ujson.Obj(
              "id"       -> "c1",
              "type"     -> "function",
              "function" -> ujson.Obj("name" -> "search", "arguments" -> """{"q":"scala"}""")
            )
          )
        ),
        ujson.Obj("id" -> "t", "role"  -> "tool", "content"      -> "found", "toolCallId" -> "c1"),
        ujson.Obj("id" -> "a2", "role" -> "assistant", "content" -> "done"),
        user("second")
      )()
    )
    in.seed shouldBe Vector(
      UserMessage("first"),
      AssistantMessage("looking", Seq(ToolCall(ToolCallId("c1"), "search", ujson.Obj("q" -> "scala")))),
      ToolMessage("found", ToolCallId("c1")),
      AssistantMessage("done")
    )
    in.message shouldBe Some(UserMessage("second"))
    in.unseedable shouldBe empty
  }

  it should "drop reasoning and activity messages and record system and developer ones as unseedable" in {
    val in = parsed(
      body(
        ujson.Obj("id" -> "s", "role" -> "system", "content"        -> "be terse"),
        ujson.Obj("id" -> "d", "role" -> "developer", "content"     -> "dev note"),
        ujson.Obj("id" -> "r", "role" -> "reasoning", "content"     -> "thinking"),
        ujson.Obj("id" -> "x", "role" -> "activity", "activityType" -> "plan", "content" -> ujson.Obj()),
        user("q")
      )()
    )
    in.seed shouldBe empty
    in.unseedable shouldBe Vector("system", "developer")
    in.message shouldBe Some(UserMessage("q"))
  }

  it should "refuse a malformed earlier message and an unknown role" in {
    AguiInput.parse(body(ujson.Obj("id" -> "t", "role" -> "tool", "content" -> "x"), user("q"))()).left.value shouldBe
      a[ValidationError]
    AguiInput.parse(body(ujson.Obj("id" -> "w", "role" -> "wizard", "content" -> "x"), user("q"))()).left.value shouldBe
      a[ValidationError]
  }

  it should "take text, image, audio and document parts of a user message, from data, a URL or a provider file" in {
    val png = java.util.Base64.getEncoder.encodeToString(Array[Byte](1, 2, 3))
    val in = parsed(
      body(
        ujson.Obj(
          "id"   -> "u",
          "role" -> "user",
          "content" -> ujson.Arr(
            ujson.Obj("type" -> "text", "text"    -> "what is this?"),
            ujson.Obj("type" -> "image", "source" -> ujson.Obj("type" -> "url", "value" -> "https://x.test/a.png")),
            ujson.Obj(
              "type"   -> "image",
              "source" -> ujson.Obj("type" -> "data", "value" -> png, "mimeType" -> "image/png")
            ),
            ujson.Obj(
              "type" -> "document",
              "source" -> ujson.Obj(
                "type"     -> "file",
                "value"    -> "file-1",
                "provider" -> "openai",
                "mimeType" -> "application/pdf"
              )
            )
          )
        )
      )()
    )
    val parts = in.message.value.parts
    parts should have size 4
    parts.head shouldBe ContentPart.Text("what is this?")
    parts(1) shouldBe ContentPart.image(MediaSource.Url(URI.create("https://x.test/a.png")), MediaType.Png).value
    parts(2) shouldBe ContentPart.image(MediaSource.Inline(IArray[Byte](1, 2, 3)), MediaType.Png).value
    parts(3).kind should include("provider file openai")
  }

  it should "take no message when the trailing user message has a part llm4s does not hold" in {
    val video = ujson.Obj("type" -> "video", "source" -> ujson.Obj("type" -> "url", "value" -> "https://x.test/v.mp4"))
    val noProvider =
      ujson.Obj("type" -> "image", "source" -> ujson.Obj("type" -> "file", "value" -> "f", "mimeType" -> "image/png"))
    for part <- Seq(video, noProvider) do
      parsed(body(ujson.Obj("id" -> "u", "role" -> "user", "content" -> ujson.Arr(part)))()).message shouldBe None
  }

  it should "decode resume entries: resolved with a payload, resolved without one, cancelled" in {
    val in = parsed(
      body()(
        "resume" -> ujson.Arr(
          ujson.Obj("interruptId" -> "i1", "status" -> "resolved", "payload"   -> ujson.Obj("approved" -> true)),
          ujson.Obj("interruptId" -> "i2", "status" -> "resolved"),
          ujson.Obj("interruptId" -> "i3", "status" -> "cancelled", "metadata" -> ujson.Obj("k" -> "v"))
        )
      )
    )
    in.resume shouldBe Vector(
      AguiResume.Resolved("i1", Some(ujson.Obj("approved" -> true))),
      AguiResume.Resolved("i2", None),
      AguiResume.Cancelled("i3")
    )
  }

  it should "take a null or absent resume as none, and refuse a bad status, a missing id or an id answered twice" in {
    parsed(body()("resume" -> ujson.Null)).resume shouldBe empty
    val bad = Seq(
      ujson.Arr(ujson.Obj("interruptId" -> "i1", "status" -> "maybe")),
      ujson.Arr(ujson.Obj("status" -> "resolved")),
      ujson.Arr(
        ujson.Obj("interruptId" -> "i1", "status" -> "resolved"),
        ujson.Obj("interruptId" -> "i1", "status" -> "cancelled")
      ),
      ujson.Obj()
    )
    for r <- bad do AguiInput.parse(body()("resume" -> r)).left.value shouldBe a[ValidationError]
  }

  it should "ignore state, tools, context and forwardedProps whether absent, null or present, naming those present" in {
    parsed(body(user("q"))()).ignored shouldBe empty
    parsed(
      body(user("q"))(
        "state"          -> ujson.Null,
        "tools"          -> ujson.Null,
        "context"        -> ujson.Null,
        "forwardedProps" -> ujson.Null
      )
    ).ignored shouldBe empty
    val present = parsed(
      body(user("q"))(
        "state"   -> ujson.Obj("count" -> 1),
        "tools"   -> ujson.Arr(ujson.Obj("name" -> "confirm", "description" -> "d", "parameters" -> ujson.Obj())),
        "context" -> ujson.Arr(ujson.Obj("description" -> "d", "value" -> "v")),
        "forwardedProps" -> ujson.Obj("x" -> 1)
      )
    )
    present.ignored shouldBe Set("state", "tools", "context", "forwardedProps")
    present.message shouldBe Some(UserMessage("q"))
  }

  it should "refuse each malformed message shape the 1.0 schema rules out" in {
    def refused(messages: ujson.Value*) = AguiInput.parse(body(messages*)()).left.value shouldBe a[ValidationError]
    val q                               = user("q")
    def assistant(calls: ujson.Value)   = ujson.Obj("id" -> "a", "role" -> "assistant", "toolCalls" -> calls)
    refused(assistant(ujson.Obj()), q)
    refused(assistant(ujson.Arr(ujson.Obj("id" -> "c", "type" -> "function"))), q)
    refused(ujson.Obj("id" -> "u", "role" -> "user", "content" -> 3), q)
    refused(ujson.Obj("id" -> "u", "role" -> "user", "content" -> ujson.Arr(ujson.Obj("type" -> "image"))), q)
    refused(ujson.Obj("id" -> "u", "role" -> "user", "content" -> ujson.Arr(ujson.Obj("type" -> "sticker"))), q)
    refused(ujson.Obj("id" -> "s", "role" -> "system"), q)
    refused(ujson.Obj("id" -> "u", "role" -> 1, "content" -> "x"))
    AguiInput.parse(body(q)("protocolVersion" -> 1)).left.value shouldBe a[ValidationError]
  }

  it should "name the full path of a bad field inside a tool call's function or a media part's source" in {
    def field(messages: ujson.Value*): String =
      AguiInput.parse(body(messages*)()).left.value.asInstanceOf[ValidationError].field
    val q                           = user("q")
    def assistant(call: ujson.Obj)  = ujson.Obj("id" -> "a", "role" -> "assistant", "toolCalls" -> ujson.Arr(call))
    def call(function: ujson.Value) = ujson.Obj("id" -> "c", "type" -> "function", "function" -> function)
    def image(source: ujson.Value)  = ujson.Obj("type" -> "image", "source" -> source)
    def userParts(part: ujson.Obj)  = ujson.Obj("id" -> "u", "role" -> "user", "content" -> ujson.Arr(part))

    field(assistant(call(ujson.Obj("arguments" -> "{}"))), q) shouldBe "messages[0].toolCalls[0].function.name"
    field(assistant(call(ujson.Obj("name" -> "n"))), q) shouldBe "messages[0].toolCalls[0].function.arguments"
    field(assistant(call(ujson.Str("f"))), q) shouldBe "messages[0].toolCalls[0].function"
    field(userParts(image(ujson.Obj("type" -> "url")))) shouldBe "messages[0].content[0].source.value"
    field(userParts(image(ujson.Obj("value" -> "https://x.test/i.png")))) shouldBe "messages[0].content[0].source.type"
    field(userParts(image(ujson.Str("s")))) shouldBe "messages[0].content[0].source"
  }

  it should "list an earlier message whose content llm4s does not hold as unseedable by its role, not refuse the input" in {
    // decision 7: earlier messages matter only when they seed a new thread, so one llm4s cannot hold is no error here
    val video =
      ujson.Arr(ujson.Obj("type" -> "video", "source" -> ujson.Obj("type" -> "url", "value" -> "https://x.test/v.mp4")))
    val notJson = ujson.Arr(
      ujson.Obj("id" -> "c", "type" -> "function", "function" -> ujson.Obj("name" -> "n", "arguments" -> "{not json"))
    )
    val in = parsed(
      body(
        user("kept"),
        ujson.Obj("id" -> "u", "role"  -> "user", "content"        -> video),
        ujson.Obj("id" -> "t", "role"  -> "tool", "toolCallId"     -> "c", "content" -> video),
        ujson.Obj("id" -> "a1", "role" -> "assistant", "toolCalls" -> notJson),
        ujson.Obj("id" -> "a2", "role" -> "assistant"),
        user("q")
      )()
    )
    in.unseedable shouldBe Vector("user", "tool", "assistant", "assistant")
    in.seed shouldBe Vector(UserMessage("kept"))
    in.message shouldBe Some(UserMessage("q"))
  }

  // #4171: a body whose ignored `state` is `arrays` nested arrays around 1; the body object is level 1, so the body
  // nests arrays + 1 deep
  private def nestedBody(arrays: Int): String =
    """{"threadId": "t1", "runId": "run-1", "messages": [{"id": "u", "role": "user", "content": "hi"}], "state": """ +
      "[" * arrays + "1" + "]" * arrays + "}"

  // #4171: an earlier assistant message whose one call's `arguments` string is `depth` nested arrays around 1
  private def withArguments(depth: Int): ujson.Obj =
    val arguments = "[" * depth + "1" + "]" * depth
    body(
      ujson.Obj(
        "id"   -> "a1",
        "role" -> "assistant",
        "toolCalls" -> ujson.Arr(
          ujson
            .Obj("id" -> "c1", "type" -> "function", "function" -> ujson.Obj("name" -> "n", "arguments" -> arguments))
        )
      ),
      user("q")
    )()

  it should "refuse a body nested more than 512 levels deep with a ValidationError, without an exception (#4171)" in {
    Seq(513, 5000).foreach { depth =>
      val refused = AguiInput.parse(nestedBody(depth - 1)).left.value
      refused shouldBe a[ValidationError]
      refused.message should include("512 levels deep")
    }
  }

  it should "still accept a body nested exactly 512 levels deep (#4171)" in {
    AguiInput.parse(nestedBody(511)).value.message shouldBe Some(UserMessage("hi"))
  }

  it should "refuse toolCalls[].function.arguments nested more than 512 levels deep with a ValidationError (#4171)" in {
    Seq(513, 5000).foreach { depth =>
      val refused = AguiInput.parse(withArguments(depth)).left.value
      refused shouldBe a[ValidationError]
      refused.message should include("messages[0].toolCalls[0].function.arguments")
      refused.message should include("512 levels deep")
    }
    // the same input as text, where the arguments' brackets sit inside a string and the body itself is shallow
    AguiInput.parse(ujson.write(withArguments(513))).left.value shouldBe a[ValidationError]
  }

  it should "still accept toolCalls[].function.arguments nested exactly 512 levels deep (#4171)" in {
    val in = parsed(withArguments(512))
    in.seed.loneElement shouldBe a[AssistantMessage]
    in.unseedable shouldBe empty
  }

  it should "take audio from data, and no part from an unknown source or a media type of the wrong kind" in {
    val wav = java.util.Base64.getEncoder.encodeToString(Array[Byte](9, 9))
    def single(part: ujson.Obj) =
      parsed(body(ujson.Obj("id" -> "u", "role" -> "user", "content" -> ujson.Arr(part)))()).message
    single(
      ujson.Obj("type" -> "audio", "source" -> ujson.Obj("type" -> "data", "value" -> wav, "mimeType" -> "audio/wav"))
    ).value.parts.loneElement.kind should startWith("audio")
    single(
      ujson.Obj("type" -> "image", "source" -> ujson.Obj("type" -> "ftp", "value" -> "x", "mimeType" -> "image/png"))
    ) shouldBe None
    single(
      ujson.Obj("type" -> "audio", "source" -> ujson.Obj("type" -> "url", "value" -> "https://x.test/a.png"))
    ) shouldBe None
  }

  "AguiInput.apply" should "build an input with defaults, and each setter set its field" in {
    val in = AguiInput(ThreadId("t"), "r")
    in shouldBe AguiInput.parse(ujson.Obj("threadId" -> "t", "runId" -> "r", "messages" -> ujson.Arr())).value
    val resume = Vector(AguiResume.Cancelled("i"))
    val set = in
      .withThreadId(ThreadId("t2"))
      .withRunId("r2")
      .withProtocolVersion("1.0")
      .withMessage(UserMessage("m"))
      .withSeed(Vector(UserMessage("s")))
      .withUnseedable(Vector("system"))
      .withResume(resume)
      .withIgnored(Set("tools"))
    set shouldBe AguiInput(
      ThreadId("t2"),
      "r2",
      Some("1.0"),
      Some(UserMessage("m")),
      Vector(UserMessage("s")),
      Vector("system"),
      resume,
      Set("tools")
    )
    set.withProtocolVersion(None).withMessage(None).protocolVersion shouldBe None
    resume.head.interruptId shouldBe "i"
  }

  "AguiOptions" should "default as the design says, and keep outboundBytes at least 1 and maxResubscribes at least 0" in {
    val d = AguiOptions.default
    (d.raw, d.exposeErrors, d.seedHistory, d.onIncomplete, d.strictInterrupts) shouldBe
      (false, false, false, AguiIncomplete.Refuse, false)
    d.outboundBytes shouldBe 4 * 1024 * 1024
    d.drainTimeout shouldBe 5.seconds
    d.maxResubscribes shouldBe 3
    d.withRaw(true).raw shouldBe true
    d.withOutboundBytes(0).outboundBytes shouldBe 1
    d.withMaxResubscribes(-1).maxResubscribes shouldBe 0
    AguiOptions(outboundBytes = -5, maxResubscribes = -2) shouldBe d.withOutboundBytes(1).withMaxResubscribes(0)
  }

  "tool messages" should "be read in time linear in how many a client sends" in {
    def tool(i: Int): ujson.Value =
      ujson.Obj("id" -> s"m$i", "role" -> "tool", "toolCallId" -> s"c$i", "content" -> "x")
    val said: ujson.Value = ujson.Obj("id" -> "a", "role" -> "assistant", "content" -> "ok")
    def parsed(messages: Vector[ujson.Value]) =
      AguiInput.parse(ujson.Obj("threadId" -> "t", "runId" -> "r", "messages" -> ujson.Arr.from(messages))).value
    // a few megabytes each: every result behind one text, and a text behind each result of a call sent again
    val many = Vector.tabulate(80000)(tool) :+ said
    LinearTime.timed("many results, a text behind them")(parsed(many).answeredResults should have size 80000)
    val mixed = many.take(50000) ++ Vector.fill(50000)(Vector(said, tool(0))).flatten
    LinearTime.timed("a text between results")(parsed(mixed).clientResults should have size 50000)
  }

  they should "be a result of several parts when their content is" in {
    val text = ujson.Obj("type" -> "text", "text" -> "a")
    val url  = ujson.Obj("type" -> "image", "source" -> ujson.Obj("type" -> "url", "value" -> "https://x.test/a.png"))
    val sent = ujson.Obj("id" -> "m", "role" -> "tool", "toolCallId" -> "c1", "content" -> ujson.Arr(text, url))
    parsed(body(sent)()).clientResults(ToolCallId("c1")) shouldBe ClientToolResult(
      ToolContent.Parts(
        Vector(
          ContentPart.Text("a"),
          ContentPart.image(MediaSource.Url(URI.create("https://x.test/a.png")), MediaType.Png).value
        )
      )
    )
  }

  they should "be results only of the turn that goes on: an answer and more behind them, or their id used again, ends one" in {
    def result(content: String): ujson.Value =
      ujson.Obj("id" -> "m", "role" -> "tool", "toolCallId" -> "c1", "content" -> content)
    def called(id: String): ujson.Value = ujson.Obj(
      "id"   -> "a",
      "role" -> "assistant",
      "toolCalls" -> ujson.Arr(
        ujson.Obj("id" -> id, "type" -> "function", "function" -> ujson.Obj("name" -> "f", "arguments" -> "{}"))
      )
    )
    val said: ujson.Value  = ujson.Obj("id" -> "a", "role" -> "assistant", "content" -> "ok")
    val asked: ujson.Value = ujson.Obj("id" -> "u", "role" -> "user", "content" -> "and?")
    def taken(messages: ujson.Value*) =
      val in =
        AguiInput.parse(ujson.Obj("threadId" -> "t", "runId" -> "r", "messages" -> ujson.Arr.from(messages))).value
      in.clientResults.keySet.map(_.asString) -> in.answeredResults.map((id, n) => id.asString -> n)
    val none = Set.empty[String] -> Map.empty[String, Int]
    taken(called("c1"), result("x")) shouldBe Set("c1")               -> Map.empty
    taken(called("c1"), result("x"), asked) shouldBe Set("c1")        -> Map.empty
    taken(called("c1"), result("x"), called("c2")) shouldBe Set("c1") -> Map.empty
    taken(called("c1"), result("x"), said) shouldBe Set("c1")         -> Map("c1" -> 1)
    taken(called("c1"), result("x"), said, asked) shouldBe none
    taken(called("c1"), result("x"), said, called("c2")) shouldBe none
    taken(called("c1"), result("x"), called("c1")) shouldBe none
    taken(called("c1"), result("x"), called("c1"), result("y"), said) shouldBe Set("c1") -> Map("c1" -> 2)
  }
}
