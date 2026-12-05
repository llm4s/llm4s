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
    errorCode(raw("""{"jsonrpc":"2.0","method":"GetTask"}""")) shouldBe -32600
    errorCode(raw("""{"jsonrpc":"2.0","id":{"a":1},"method":"GetTask"}""")) shouldBe -32600
    errorCode(raw("""{"jsonrpc":"1.0","id":1,"method":"GetTask"}""")) shouldBe -32600
    errorCode(raw("""{"jsonrpc":"2.0","id":1}""")) shouldBe -32600
    errorCode(raw("""{"jsonrpc":"2.0","id":1,"method":"GetTask","params":[1]}""")) shouldBe -32602
  }

  it should "echo the request's id, string or number" in {
    raw("""{"jsonrpc":"2.0","id":"abc","method":"Nope"}""")("id") shouldBe ujson.Str("abc")
    raw("""{"jsonrpc":"2.0","id":7,"method":"Nope"}""")("id") shouldBe ujson.Num(7)
    raw("""{"jsonrpc":"2.0","id":7,"method":"Nope"}""")("jsonrpc") shouldBe ujson.Str("2.0")
  }

  "A method" should "be refused with the A2A error that says why" in {
    val s = fresh
    errorCode(s.rpcCall("Nope", ujson.Obj())) shouldBe -32601
    errorCode(s.rpcCall("ListTasks", ujson.Obj())) shouldBe -32004
    errorCode(s.rpcCall("SubscribeToTask", ujson.Obj("id" -> "t"))) shouldBe -32004
    Seq(
      "CreateTaskPushNotificationConfig",
      "GetTaskPushNotificationConfig",
      "ListTaskPushNotificationConfigs",
      "DeleteTaskPushNotificationConfig"
    ).foreach(m => errorCode(s.rpcCall(m, ujson.Obj())) shouldBe -32003)
    errorCode(s.rpcCall("GetExtendedAgentCard", ujson.Obj())) shouldBe -32007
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

  it should "refuse returnImmediately and output modes without text" in {
    val s       = fresh
    val message = userMessage(Seq(text("hi")))
    def code(configuration: ujson.Obj) =
      errorCode(s.rpcCall("SendMessage", ujson.Obj("message" -> message, "configuration" -> configuration)))
    code(ujson.Obj("returnImmediately" -> true)) shouldBe -32004
    code(ujson.Obj("acceptedOutputModes" -> ujson.Arr("image/png"))) shouldBe -32005
  }

  it should "refuse a streamed message the same way, with one error response" in {
    val replies = events(fresh.handle(rpc("SendStreamingMessage", ujson.Obj()), A2aScope.Unscoped))
    replies.map(errorCode) shouldBe Vector(-32602)
  }

  extension (o: ujson.Obj)
    private def tap(f: ujson.Obj => Unit): ujson.Obj =
      f(o)
      o
