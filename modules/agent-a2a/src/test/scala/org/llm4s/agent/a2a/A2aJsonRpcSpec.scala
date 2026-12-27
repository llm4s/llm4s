package org.llm4s.agent.a2a

import org.llm4s.agent.{ AgentFixture, CompletionFixture, ScriptedLLMClient }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** The JSON-RPC envelope: malformed requests, unknown and unsupported methods, and refused messages. */
class A2aJsonRpcSpec extends AnyFlatSpec with Matchers:

  import A2aTestSupport._

  private def fresh = server(AgentFixture.plain(ScriptedLLMClient.of(CompletionFixture.simple("never"))))

  private def raw(body: String): ujson.Value = single(fresh.handle(body, A2aScope.Unscoped))

  "A malformed request" should "be answered with the JSON-RPC error for it" in {
    errorCode(raw("{not json")) shouldBe -32700
    raw("{not json")("id") shouldBe ujson.Null
    errorCode(raw("""[{"jsonrpc":"2.0","id":1,"method":"GetTask"}]""")) shouldBe -32600
    errorCode(raw("""{"jsonrpc":"2.0","id":null,"method":"GetTask"}""")) shouldBe -32600
    // no id, and not a well-formed notification either
    errorCode(raw("{}")) shouldBe -32600
    errorCode(raw("""{"jsonrpc":"2.0"}""")) shouldBe -32600
    errorCode(raw("""{"jsonrpc":"2.0","id":{"a":1},"method":"GetTask"}""")) shouldBe -32600
    errorCode(raw("""{"jsonrpc":"1.0","id":1,"method":"GetTask"}""")) shouldBe -32600
    errorCode(raw("""{"jsonrpc":"2.0","id":1}""")) shouldBe -32600
    errorCode(raw("""{"jsonrpc":"2.0","id":1,"method":"GetTask","params":[1]}""")) shouldBe -32602
  }

  "A notification, a request with no id" should "run nothing and take no reply" in {
    val client = ScriptedLLMClient.of(CompletionFixture.simple("never"))
    val s      = server(AgentFixture.plain(client))
    val body =
      ujson.Obj("jsonrpc" -> "2.0", "method" -> "SendMessage", "params" -> sendParams(userMessage(Seq(text("hi")))))
    s.handle(ujson.write(body), A2aScope.Unscoped) shouldBe A2aReply.NoReply
    client.sent shouldBe empty
  }

  "A request of another protocol version" should "be answered VersionNotSupported, under its id, and run nothing" in {
    val client = ScriptedLLMClient.of(CompletionFixture.simple("never"))
    val s      = server(AgentFixture.plain(client))
    def call(version: Option[String], method: String = "SendMessage") =
      single(
        s.handle(rpc(method, sendParams(userMessage(Seq(text("hi")))), ujson.Str("r1")), A2aScope.Unscoped, version)
      )

    // a missing or empty version is 0.3 (A2A 1.0, 3.6.2)
    Seq(
      None,
      Some(""),
      Some(" "),
      Some("0.3"),
      Some("1.1"),
      Some("11.0"),
      Some("2.0"),
      Some("1"),
      Some("1.0-rc"),
      Some("1x0")
    )
      .foreach { version =>
        withClue(version) {
          val refused = call(version)
          errorCode(refused) shouldBe -32009
          refused("id").str shouldBe "r1"
          refused("error")("message").str should include("speaks A2A 1.0")
        }
      }
    // a 0.3 client's method name does not exist in 1.0: the version is the useful answer
    val old = call(None, "message/send")
    errorCode(old) shouldBe -32009
    old("error")("message").str should include("0.3")
    // a stream is refused as one JSON response
    errorCode(call(Some("0.3"), "SendStreamingMessage")) shouldBe -32009
    client.sent shouldBe empty
  }

  it should "still be told what is wrong with a malformed body, and not be answered when it is a notification" in {
    errorCode(single(fresh.handle("{not json", A2aScope.Unscoped, None))) shouldBe -32700
    fresh.handle("""{"jsonrpc":"2.0","method":"GetTask"}""", A2aScope.Unscoped, Some("0.3")) shouldBe A2aReply.NoReply
  }

  "A request of version 1.0" should "be handled, whatever its patch number" in {
    Seq("1.0", " 1.0 ", "1.0.0", "1.0.12").foreach { version =>
      withClue(version) {
        val body = rpc("SendMessage", sendParams(userMessage(Seq(text("hi")))))
        state(task(single(fresh.handle(body, A2aScope.Unscoped, Some(version))))) shouldBe "TASK_STATE_COMPLETED"
      }
    }
  }

  "A request nested too deep" should "be refused unparsed, where its JSON would overflow the stack" in {
    def nested(depth: Int) = "[" * depth + "]" * depth
    def body(data: String) =
      s"""{"jsonrpc":"2.0","id":1,"method":"SendMessage","params":{"message":{"role":"ROLE_USER","messageId":"m","parts":[{"data":$data}]}}}"""
    val deep = raw(body(nested(100000)))
    errorCode(deep) shouldBe -32600
    deep("id") shouldBe ujson.Null
    deep("error")("message").str should include("deeper than 64")
    errorCode(raw(body(nested(Request.MaxDepth - 4)))) shouldBe -32600

    // five levels of envelope leave 59 for the data; brackets and escaped quotes inside a string open nothing
    state(task(raw(body(nested(Request.MaxDepth - 5))))) shouldBe "TASK_STATE_COMPLETED"
    val quoted = ujson.write(ujson.Str("\\\"" + "[{" * 1000))
    state(task(raw(body(quoted)))) shouldBe "TASK_STATE_COMPLETED"
  }

  "A request longer than maxRequestChars" should "be refused unparsed" in {
    val s = server(AgentFixture.plain(ScriptedLLMClient.of()), A2aOptions(maxRequestChars = 100))
    val r = single(s.handle(rpc("GetTask", ujson.Obj("id" -> ("x" * 100))), A2aScope.Unscoped))
    errorCode(r) shouldBe -32600
    r("error")("message").str should include("longer than 100 characters")
    errorCode(single(s.handle(rpc("GetTask", ujson.Obj("id" -> "x")), A2aScope.Unscoped))) shouldBe -32001
  }

  "A request's id" should "be echoed, string or number" in {
    raw("""{"jsonrpc":"2.0","id":"abc","method":"Nope"}""")("id") shouldBe ujson.Str("abc")
    raw("""{"jsonrpc":"2.0","id":7,"method":"Nope"}""")("id") shouldBe ujson.Num(7)
    raw("""{"jsonrpc":"2.0","id":7,"method":"Nope"}""")("jsonrpc") shouldBe ujson.Str("2.0")
  }

  "A method" should "be refused with the A2A error that says why" in {
    val s = fresh
    errorCode(s.rpcCall("Nope", ujson.Obj())) shouldBe -32601
    errorCode(s.rpcCall("SubscribeToTask", ujson.Obj("id" -> "t"))) shouldBe -32004
    Seq(
      "CreateTaskPushNotificationConfig",
      "GetTaskPushNotificationConfig",
      "ListTaskPushNotificationConfigs",
      "DeleteTaskPushNotificationConfig"
    ).foreach(m => errorCode(s.rpcCall(m, ujson.Obj())) shouldBe -32003)
    errorCode(s.rpcCall("GetExtendedAgentCard", ujson.Obj())) shouldBe -32004
  }

  it should "take no params as an empty object" in {
    errorCode(raw("""{"jsonrpc":"2.0","id":1,"method":"GetTask"}""")) shouldBe -32602
  }

  "GetTask and CancelTask" should "need an id, and answer TaskNotFoundError for an unknown one" in {
    val s = fresh
    errorCode(s.rpcCall("GetTask", ujson.Obj())) shouldBe -32602
    errorCode(s.rpcCall("CancelTask", ujson.Obj("id" -> ""))) shouldBe -32602
    errorCode(s.rpcCall("GetTask", ujson.Obj("id" -> "missing"))) shouldBe -32001
    errorCode(s.rpcCall("CancelTask", ujson.Obj("id" -> "missing"))) shouldBe -32001
  }

  "GetTask" should "read historyLength as ProtoJSON reads an int32, and refuse one below 0" in {
    val s                               = fresh
    val id                              = task(s.send(userMessage(Seq(text("hi")))))("id").str
    def get(historyLength: ujson.Value) = s.rpcCall("GetTask", ujson.Obj("id" -> id, "historyLength" -> historyLength))
    val tooLarge                        = Int.MaxValue + 1.0
    val refused =
      Seq[ujson.Value](-5, "-5", 1.5, "1.5", tooLarge, tooLarge.toLong.toString, 3e10, "3e10", true, ujson.Arr(1))
    // the last four are numbers to Scala, not to JSON
    val noNumber = Seq[ujson.Value]("x", "", "NaN", "Infinity", " 10", "10d", "0x1p3", "010")
    (refused ++ noNumber).foreach(n => withClue(n)(errorCode(get(n)) shouldBe -32602))
    Seq[ujson.Value](0, "0", 10, "10", "10.0", "1e1", "1E+1", Int.MaxValue, Int.MaxValue.toString, ujson.Null).foreach(
      n => withClue(n)(state(get(n)("result")) shouldBe "TASK_STATE_COMPLETED")
    )
  }

  "SendMessage" should "refuse a message that is not a user's well-formed message" in {
    val s                        = fresh
    def code(message: ujson.Obj) = errorCode(s.send(message))
    errorCode(s.rpcCall("SendMessage", ujson.Obj())) shouldBe -32602
    code(userMessage(Seq(text("hi"))).tap(_("role") = "ROLE_AGENT")) shouldBe -32602
    code(userMessage(Seq(text("hi"))).tap { m =>
      val _ = m.obj.remove("messageId")
    }) shouldBe -32602
    code(userMessage(Nil)) shouldBe -32602
    code(userMessage(Seq(ujson.Obj("text" -> "a", "data" -> 1)))) shouldBe -32602
    code(userMessage(Seq(ujson.Obj("metadata" -> ujson.Obj())))) shouldBe -32602
    code(userMessage(Seq(ujson.Obj("url" -> "https://x/y.png")))) shouldBe -32005
    code(userMessage(Seq(ujson.Obj("raw" -> "AAAA")))) shouldBe -32005
    code(userMessage(Seq(text("hi")), contextId = Some("a/~task/b"))) shouldBe -32602
    code(userMessage(Seq(text("   ")))) shouldBe -32602
  }

  it should "refuse a field it cannot read, not take it as one that is not set" in {
    val s = fresh
    def refused(message: ujson.Obj) = {
      val response = s.send(message)
      withClue(response)(errorCode(response) shouldBe -32602)
    }
    refused(userMessage(Seq(text("hi"))).tap(_("contextId") = 5))
    refused(userMessage(Seq(text("hi"))).tap(_("taskId") = 5))
    refused(userMessage(Seq(text("hi"), ujson.Obj("text" -> 5))))
    refused(userMessage(Seq(ujson.Obj("text" -> "hi", "data" -> ujson.Null))))

    Seq[ujson.Value](
      "x",
      ujson.Obj("historyLength"       -> -5),
      ujson.Obj("historyLength"       -> 1.5),
      ujson.Obj("historyLength"       -> "x"),
      ujson.Obj("historyLength"       -> 3e10),
      ujson.Obj("returnImmediately"   -> "yes"),
      ujson.Obj("acceptedOutputModes" -> "text/plain"),
      ujson.Obj("acceptedOutputModes" -> ujson.Arr("text/plain", 5))
    ).foreach { configuration =>
      val params = ujson.Obj("message" -> userMessage(Seq(text("hi"))), "configuration" -> configuration)
      withClue(configuration)(errorCode(s.rpcCall("SendMessage", params)) shouldBe -32602)
    }
  }

  it should "take null as not set, except for a data part, whose value it is" in {
    val names = Seq("historyLength", "returnImmediately", "acceptedOutputModes")
    Seq[ujson.Value](ujson.Null, ujson.Obj.from(names.map(_ -> ujson.Null)), ujson.Obj("historyLength" -> 0)).foreach {
      configuration =>
        val part    = ujson.Obj("text" -> "hi", "url" -> ujson.Null, "raw" -> ujson.Null)
        val message = userMessage(Seq(part)).tap(_("contextId") = ujson.Null).tap(_("taskId") = ujson.Null)
        val sent    = fresh.rpcCall("SendMessage", ujson.Obj("message" -> message, "configuration" -> configuration))
        withClue(sent)(state(task(sent)) shouldBe "TASK_STATE_COMPLETED")
    }
    state(task(fresh.send(userMessage(Seq(ujson.Obj("data" -> ujson.Null)))))) shouldBe "TASK_STATE_COMPLETED"
    errorCode(fresh.send(userMessage(Seq(ujson.Obj("text" -> ujson.Null))))) shouldBe -32602
  }

  it should "refuse returnImmediately and output modes without text" in {
    val s       = fresh
    val message = userMessage(Seq(text("hi")))
    def code(configuration: ujson.Obj) =
      errorCode(s.rpcCall("SendMessage", ujson.Obj("message" -> message, "configuration" -> configuration)))
    code(ujson.Obj("returnImmediately" -> true)) shouldBe -32004
    code(ujson.Obj("acceptedOutputModes" -> ujson.Arr("image/png"))) shouldBe -32005
  }

  it should "accept a text output mode with parameters or in another case" in {
    def sent(modes: String*) =
      fresh.rpcCall(
        "SendMessage",
        ujson.Obj(
          "message"       -> userMessage(Seq(text("hi"))),
          "configuration" -> ujson.Obj("acceptedOutputModes" -> ujson.Arr.from(modes.map(ujson.Str(_))))
        )
      )
    state(task(sent("text/plain; charset=utf-8"))) shouldBe "TASK_STATE_COMPLETED"
    state(task(sent("Text/Plain"))) shouldBe "TASK_STATE_COMPLETED"
    state(task(sent("application/json", " TEXT/* "))) shouldBe "TASK_STATE_COMPLETED"
    errorCode(sent("text/markdown; charset=utf-8")) shouldBe -32005
  }

  it should "refuse a streamed message the same way, with one error response" in {
    val replies = events(fresh.handle(rpc("SendStreamingMessage", ujson.Obj()), A2aScope.Unscoped))
    replies.map(errorCode) shouldBe Vector(-32602)
  }

  extension (o: ujson.Obj)
    private def tap(f: ujson.Obj => Unit): ujson.Obj =
      f(o)
      o
