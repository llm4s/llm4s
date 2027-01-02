package org.llm4s.agent.a2a

import org.llm4s.agent.{ Agent, AgentFixture, CompletionFixture, FailingLLMClient, ScriptedLLMClient, SpecTools }
import org.llm4s.agent.SpecTools.{ call, calling, Text }
import org.llm4s.agent.graph.{
  ClaimRequest,
  ForwardingCheckpointer,
  GraphRuntime,
  InMemoryCheckpointer,
  Principal,
  TenantId,
  ThreadId
}
import org.llm4s.agent.graph.middleware.{ ApprovalMiddleware, GuardrailMiddleware }
import org.llm4s.agent.graph.tool.{ AgentTool, ToolContent, ToolContext, ToolOutcome }
import org.llm4s.agent.guardrails.InputGuardrail
import org.llm4s.agent.guardrails.builtin.LengthCheck
import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.model.{ ToolMessage, UserMessage }
import org.llm4s.testutil.TestTimeLimit
import org.llm4s.toolapi.{ Schema, SchemaDefinition }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import upickle.default.ReadWriter

import java.util.concurrent.CopyOnWriteArrayList
import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters._

/** Tasks over `SendMessage`, `GetTask` and `CancelTask`: answers, input-required and resume, failures, tenancy. */
class A2aTaskSpec extends AnyFlatSpec with TestTimeLimit with Matchers:

  import A2aTestSupport._

  final case class Confirm(prompt: String) derives ReadWriter
  final case class Answer(ok: Boolean) derives ReadWriter

  private val ran = new CopyOnWriteArrayList[String]()

  private val deploy = SpecTools.tool("deploy") { (a, _) =>
    ran.add(a.text)
    ToolOutcome.success(ToolContent.Json(ujson.Str(s"deployed ${a.text}")))
  }

  private def approving(client: ScriptedLLMClient): Agent =
    AgentFixture.built(
      Agent
        .builder("assistant", client)
        .withToolSet(SpecTools.set(deploy))
        .withMiddleware(new ApprovalMiddleware(request => Some(s"review ${request.call.id}")))
    )

  private def toolResults(client: ScriptedLLMClient): Vector[String] =
    client.sent.lastOption.toVector.flatten.collect { case t: ToolMessage => t.content }

  "A message" should "start a task on a new context that completes with the answer as an artifact" in {
    val client = ScriptedLLMClient.of(CompletionFixture.simple("Paris"))
    val s      = server(AgentFixture.plain(client))
    val t      = task(s.send(userMessage(Seq(text("Capital of France?")))))

    state(t) shouldBe "TASK_STATE_COMPLETED"
    answerText(t) shouldBe "Paris"
    t("artifacts")(0)("name").str shouldBe "answer"
    t("contextId").str should not be empty
    t.obj.contains("history") shouldBe false
    client.sent.head.collect { case u: UserMessage => u.content } shouldBe Vector("Capital of France?")
    s.rpcCall("GetTask", ujson.Obj("id" -> t("id")))("result") shouldBe t
    // a task carries no history, so historyLength has nothing to limit
    s.rpcCall("GetTask", ujson.Obj("id" -> t("id"), "historyLength" -> 5))("result") shouldBe t
  }

  it should "continue its context's thread, and join text and data parts into the turn's query" in {
    val client = ScriptedLLMClient.of(CompletionFixture.simple("one"), CompletionFixture.simple("two"))
    val s      = server(AgentFixture.plain(client))
    val first  = task(s.send(userMessage(Seq(text("first")), contextId = Some("ctx-1"))))
    val second =
      task(
        s.send(userMessage(Seq(text("second"), ujson.Obj("data" -> ujson.Obj("k" -> 1))), contextId = Some("ctx-1")))
      )

    first("contextId").str shouldBe "ctx-1"
    second("contextId").str shouldBe "ctx-1"
    second("id") should not be first("id")
    answerText(second) shouldBe "two"
    val users = client.sent(1).collect { case u: UserMessage => u.content }
    users shouldBe Vector("first", "second\n{\"k\":1}")
  }

  it should "take an empty contextId as none: a new context for a message, the task's own for an answer" in {
    ran.clear()
    val client = ScriptedLLMClient.of(calling(call("c1", "deploy", "prod")), CompletionFixture.simple("shipped"))
    val s      = server(approving(client))
    val parked = task(s.send(userMessage(Seq(text("deploy")), contextId = Some(""), taskId = Some(""))))
    state(parked) shouldBe "TASK_STATE_INPUT_REQUIRED"
    parked("contextId").str should not be empty

    val answer = answers(interrupts(parked).head("id").str -> ujson.Obj("decision" -> "approve"))
    val done   = task(s.send(userMessage(Seq(answer), contextId = Some(""), taskId = Some(parked("id").str))))
    state(done) shouldBe "TASK_STATE_COMPLETED"
    done("id") shouldBe parked("id")
    done("contextId") shouldBe parked("contextId")
  }

  "A suspended turn" should "be input-required, listing its approval, and complete once a message approves it" in {
    ran.clear()
    val client = ScriptedLLMClient.of(calling(call("c1", "deploy", "prod")), CompletionFixture.simple("shipped"))
    val s      = server(approving(client))
    val parked = task(s.send(userMessage(Seq(text("deploy")))))

    state(parked) shouldBe "TASK_STATE_INPUT_REQUIRED"
    val Vector(interrupt) = interrupts(parked)
    interrupt("kind").str shouldBe "approval"
    interrupt("tool").str shouldBe "deploy"
    interrupt("toolCallId").str shouldBe "c1"
    interrupt("arguments") shouldBe ujson.Obj("text" -> "prod")
    interrupt("reason").str shouldBe "review c1"
    parked("status")("message")("role").str shouldBe "ROLE_AGENT"
    parked("status")("message")("taskId") shouldBe parked("id")
    s.rpcCall("GetTask", ujson.Obj("id" -> parked("id")))("result") shouldBe parked

    val id = interrupt("id").str
    val done = task(
      s.send(
        userMessage(
          Seq(answers(id -> ujson.Obj("decision" -> "approve"))),
          contextId = Some(parked("contextId").str),
          taskId = Some(parked("id").str)
        )
      )
    )
    done("id") shouldBe parked("id")
    state(done) shouldBe "TASK_STATE_COMPLETED"
    answerText(done) shouldBe "shipped"
    ran.asScala.toVector shouldBe Vector("prod")
  }

  it should "run a rejection with its reason, and an edit with its arguments" in {
    ran.clear()
    val rejecting = ScriptedLLMClient.of(calling(call("c1", "deploy", "prod")), CompletionFixture.simple("ok"))
    val s1        = server(approving(rejecting))
    val p1        = task(s1.send(userMessage(Seq(text("deploy")))))
    val r1 = s1.send(
      userMessage(
        Seq(answers(interrupts(p1).head("id").str -> ujson.Obj("decision" -> "reject", "reason" -> "Friday"))),
        taskId = Some(p1("id").str)
      )
    )
    state(task(r1)) shouldBe "TASK_STATE_COMPLETED"
    toolResults(rejecting).head should include("Friday")
    ran.size shouldBe 0

    val editing = ScriptedLLMClient.of(calling(call("c1", "deploy", "prod")), CompletionFixture.simple("ok"))
    val s2      = server(approving(editing))
    val p2      = task(s2.send(userMessage(Seq(text("deploy")))))
    val edit    = ujson.Obj("decision" -> "edit", "arguments" -> ujson.Obj("text" -> "canary"))
    state(
      task(s2.send(userMessage(Seq(answers(interrupts(p2).head("id").str -> edit)), taskId = Some(p2("id").str))))
    ) shouldBe
      "TASK_STATE_COMPLETED"
    ran.asScala.toVector shouldBe Vector("canary")
  }

  it should "give a rejection without a reason a default one" in {
    val client = ScriptedLLMClient.of(calling(call("c1", "deploy", "prod")), CompletionFixture.simple("ok"))
    val s      = server(approving(client))
    val p      = task(s.send(userMessage(Seq(text("deploy")))))
    s.send(
      userMessage(
        Seq(answers(interrupts(p).head("id").str -> ujson.Obj("decision" -> "reject"))),
        taskId = Some(p("id").str)
      )
    )
    toolResults(client).head should include("rejected by the client")
  }

  it should "refuse a bad answer and stay input-required, so a good one still resumes it" in {
    val client = ScriptedLLMClient.of(calling(call("c1", "deploy", "prod")), CompletionFixture.simple("shipped"))
    val s      = server(approving(client))
    val p      = task(s.send(userMessage(Seq(text("deploy")))))
    val id     = interrupts(p).head("id").str
    def answering(parts: ujson.Value*) = s.send(userMessage(parts, taskId = Some(p("id").str)))

    errorCode(answering(answers(id -> ujson.Obj("decision" -> "maybe")))) shouldBe -32602
    errorCode(answering(answers(id -> ujson.Obj("decision" -> "edit")))) shouldBe -32602
    errorCode(answering(answers(id -> ujson.Str("yes")))) shouldBe -32602
    errorCode(answering(answers("not-pending" -> ujson.Obj("decision" -> "approve")))) shouldBe -32602
    errorCode(answering(ujson.Obj("data" -> ujson.Obj("answers" -> ujson.Arr())))) shouldBe -32602
    errorCode(answering(ujson.Obj("data" -> ujson.Obj("answers" -> ujson.Obj())))) shouldBe -32602
    errorCode(answering(text("approve please"))) shouldBe -32602
    errorCode(
      s.send(userMessage(Seq(answers(id -> ujson.Obj("decision" -> "approve"))), Some("other"), Some(p("id").str)))
    ) shouldBe
      -32602
    state(s.rpcCall("GetTask", ujson.Obj("id" -> p("id")))("result")) shouldBe "TASK_STATE_INPUT_REQUIRED"

    state(task(answering(answers(id -> ujson.Obj("decision" -> "approve"))))) shouldBe "TASK_STATE_COMPLETED"
  }

  it should "refuse a new task on its context, without repeating the id of the task that waits" in {
    val client = ScriptedLLMClient.of(calling(call("c1", "deploy", "prod")))
    val s      = server(approving(client))
    val p      = task(s.send(userMessage(Seq(text("deploy")))))
    val r      = s.send(userMessage(Seq(text("something else")), contextId = Some(p("contextId").str)))
    errorCode(r) shouldBe -32602
    r("error")("message").str should include("waiting for input")
    (r("error")("message").str should not).include(p("id").str)
  }

  it should "stay input-required with the rest pending when only some are answered" in {
    ran.clear()
    val client = ScriptedLLMClient.of(
      calling(call("c1", "deploy", "one"), call("c2", "deploy", "two")),
      CompletionFixture.simple("both")
    )
    val s       = server(approving(client))
    val p       = task(s.send(userMessage(Seq(text("deploy twice")))))
    val ids     = interrupts(p).map(_("id").str)
    val approve = ujson.Obj("decision" -> "approve")
    ids should have size 2

    val partial = task(s.send(userMessage(Seq(answers(ids.head -> approve)), taskId = Some(p("id").str))))
    state(partial) shouldBe "TASK_STATE_INPUT_REQUIRED"
    interrupts(partial).map(_("id").str) shouldBe ids.tail

    val done = task(s.send(userMessage(Seq(answers(ids(1) -> approve)), taskId = Some(p("id").str))))
    answerText(done) shouldBe "both"
  }

  "A tool's question" should "list the schema of its answer when the tool declares one" in {
    val schema = Schema.`object`[Answer]("Whether to go on").withRequiredField("ok", Schema.boolean("Go on"))
    def asking(answerSchema: Option[SchemaDefinition[Answer]]) =
      new AgentTool.Asking[Text, Confirm, Answer](SpecTools.spec("confirm"), answerSchema) {
        def execute(args: Text, context: ToolContext): ToolOutcome = ask(Confirm(s"really ${args.text}?"))
        def resume(args: Text, question: Confirm, answer: Answer, context: ToolContext): ToolOutcome =
          ToolOutcome.success(ToolContent.Json(ujson.Str(s"${answer.ok}")))
      }
    def listed(answerSchema: Option[SchemaDefinition[Answer]]) =
      val client = ScriptedLLMClient.of(calling(call("c1", "confirm", "go")))
      val agent =
        AgentFixture.built(Agent.builder("assistant", client).withToolSet(SpecTools.set(asking(answerSchema))))
      interrupts(task(server(agent).send(userMessage(Seq(text("go")))))).head.obj.get("answerSchema")

    listed(Some(schema)) shouldBe Some(schema.toJsonSchema(false))
    listed(None) shouldBe None
  }

  it should "be answered by the text of a message on its task" in {
    val asker = new AgentTool.Asking[Text, Confirm, Answer](SpecTools.spec("confirm")) {
      def execute(args: Text, context: ToolContext): ToolOutcome = ask(Confirm(s"really ${args.text}?"))
      def resume(args: Text, question: Confirm, answer: Answer, context: ToolContext): ToolOutcome =
        ToolOutcome.success(ToolContent.Json(ujson.Str(s"${question.prompt} ${answer.ok}")))
    }
    val asking = new AgentTool.Asking[Text, Confirm, String](SpecTools.spec("name")) {
      def execute(args: Text, context: ToolContext): ToolOutcome = ask(Confirm("your name?"))
      def resume(args: Text, question: Confirm, answer: String, context: ToolContext): ToolOutcome =
        ToolOutcome.success(ToolContent.Json(ujson.Str(s"hello $answer")))
    }
    val client = ScriptedLLMClient.of(
      calling(call("c1", "confirm", "go")),
      CompletionFixture.simple("confirmed"),
      calling(call("c2", "name", "x")),
      CompletionFixture.simple("greeted")
    )
    val s = server(AgentFixture.built(Agent.builder("assistant", client).withToolSet(SpecTools.set(asker, asking))))

    val p         = task(s.send(userMessage(Seq(text("ask me")), contextId = Some("q"))))
    val Vector(q) = interrupts(p)
    q("kind").str shouldBe "question"
    q("question") shouldBe ujson.Obj("prompt" -> "really go?")
    p("status")("message")("parts")(0)("text").str should endWith("\nreally go?")
    val done =
      task(s.send(userMessage(Seq(answers(q("id").str -> ujson.Obj("ok" -> true))), taskId = Some(p("id").str))))
    answerText(done) shouldBe "confirmed"

    val p2 = task(s.send(userMessage(Seq(text("greet me")), contextId = Some("q"))))
    answerText(task(s.send(userMessage(Seq(text("Ada")), taskId = Some(p2("id").str))))) shouldBe "greeted"
    toolResults(client).last should include("hello Ada")
  }

  "A finished task" should "take no further message, and not be cancelable" in {
    val s    = server(AgentFixture.plain(ScriptedLLMClient.of(CompletionFixture.simple("done"))))
    val done = task(s.send(userMessage(Seq(text("hi")))))
    val r    = s.send(userMessage(Seq(text("more")), taskId = Some(done("id").str)))
    errorCode(r) shouldBe -32004
    errorCode(s.send(userMessage(Seq(text("more")), taskId = Some("unknown")))) shouldBe -32001
    errorCode(s.rpcCall("CancelTask", ujson.Obj("id" -> done("id")))) shouldBe -32002
  }

  "An input-required task" should "be canceled by CancelTask, closing its context" in {
    ran.clear()
    val s        = server(approving(ScriptedLLMClient.of(calling(call("c1", "deploy", "prod")))))
    val p        = task(s.send(userMessage(Seq(text("deploy")))))
    val canceled = s.rpcCall("CancelTask", ujson.Obj("id" -> p("id")))("result")

    state(canceled) shouldBe "TASK_STATE_CANCELED"
    canceled("status")("message")("parts")(0)("text").str should include("canceled while it waited")
    s.rpcCall("GetTask", ujson.Obj("id" -> p("id")))("result") shouldBe canceled
    val approve = answers(interrupts(p).head("id").str -> ujson.Obj("decision" -> "approve"))
    errorCode(s.send(userMessage(Seq(approve), taskId = Some(p("id").str)))) shouldBe -32004
    ran.asScala shouldBe empty
    // the thread is still suspended, and only an answer continues a suspended turn
    val next = s.send(userMessage(Seq(text("again")), contextId = Some(p("contextId").str)))
    errorCode(next) shouldBe -32004
    next("error")("message").str should include("new one")
  }

  it should "be canceled once it has waited longer than inputTimeout" in {
    val client = ScriptedLLMClient.of(calling(call("c1", "deploy", "prod")))
    val s      = server(approving(client), A2aOptions(inputTimeout = 1.milli))
    val p      = task(s.send(userMessage(Seq(text("deploy")))))
    state(p) shouldBe "TASK_STATE_INPUT_REQUIRED"
    Thread.sleep(20)
    val lapsed = s.rpcCall("GetTask", ujson.Obj("id" -> p("id")))("result")
    state(lapsed) shouldBe "TASK_STATE_CANCELED"
    lapsed("status")("message")("parts")(0)("text").str should include("waited too long")
  }

  "A context suspended before a restart" should "be refused with an error that tells the client to start another" in {
    val agent  = approving(ScriptedLLMClient.of(calling(call("c1", "deploy", "prod"))))
    val before = task(server(agent).send(userMessage(Seq(text("deploy")), contextId = Some("ctx-r"))))
    val after  = server(agent)

    errorCode(after.rpcCall("GetTask", ujson.Obj("id" -> before("id")))) shouldBe -32001
    val r = after.send(userMessage(Seq(text("hello again")), contextId = Some("ctx-r")))
    errorCode(r) shouldBe -32004
    r("error")("message").str should include("unfinished turn")
  }

  "A failed run" should "fail the task, hiding the error unless exposeErrors, and leave the context usable" in {
    val failing = new FailingLLMClient(ValidationError("model", "secret upstream detail"))
    val hidden  = task(server(AgentFixture.plain(failing)).send(userMessage(Seq(text("hi")))))
    state(hidden) shouldBe "TASK_STATE_FAILED"
    hidden("status")("message")("parts")(0)("text").str shouldBe "The task failed."

    val shown =
      task(server(AgentFixture.plain(failing), A2aOptions(exposeErrors = true)).send(userMessage(Seq(text("hi")))))
    shown("status")("message")("parts")(0)("text").str should include("secret upstream detail")

    val client = new org.llm4s.agent.ScriptedLLMClient(
      Left(ValidationError("model", "boom")),
      Right(CompletionFixture.simple("recovered"))
    )
    val s = server(AgentFixture.plain(client))
    state(task(s.send(userMessage(Seq(text("one")), contextId = Some("f"))))) shouldBe "TASK_STATE_FAILED"
    answerText(task(s.send(userMessage(Seq(text("two")), contextId = Some("f"))))) shouldBe "recovered"
  }

  "A guardrail block" should "reject the task, naming the guardrail" in {
    val agent = AgentFixture.built(
      Agent
        .builder("assistant", ScriptedLLMClient.of(CompletionFixture.simple("never")))
        .withMiddleware(new GuardrailMiddleware(input = Seq(LengthCheck(1, 3)), output = Nil))
    )
    val t = task(server(agent).send(userMessage(Seq(text("far too long")))))
    state(t) shouldBe "TASK_STATE_REJECTED"
    t("status")("message")("parts")(0)("text").str should include("blocked")
    t.obj.contains("artifacts") shouldBe false
  }

  "A truncated answer" should "complete with the partial text and say it was cut off" in {
    val cut = CompletionFixture
      .simple("partial")
      .withFinishReason(org.llm4s.llmconnect.model.FinishReason.Length)
    val t = task(server(AgentFixture.plain(ScriptedLLMClient.of(cut))).send(userMessage(Seq(text("hi")))))
    state(t) shouldBe "TASK_STATE_COMPLETED"
    answerText(t) shouldBe "partial"
    t("status")("message")("parts")(0)("text").str should include("cut off")
  }

  "Tasks and contexts" should "belong to the tenant and principal that created them" in {
    ran.clear()
    val client = ScriptedLLMClient.of(
      calling(call("c1", "deploy", "prod")),
      CompletionFixture.simple("bob's"),
      CompletionFixture.simple("shipped")
    )
    val s       = server(approving(client))
    val alice   = A2aScope.Tenant(TenantId("acme"), Principal("alice"))
    val bob     = A2aScope.Tenant(TenantId("acme"), Principal("bob"))
    val other   = A2aScope.Tenant(TenantId("other"), Principal("alice"))
    val waiting = task(s.send(userMessage(Seq(text("deploy")), contextId = Some("shared")), alice))
    val id      = ujson.Obj("id" -> waiting("id"))
    val approve = answers(interrupts(waiting).head("id").str -> ujson.Obj("decision" -> "approve"))
    state(waiting) shouldBe "TASK_STATE_INPUT_REQUIRED"

    for scope <- Seq(bob, other, A2aScope.Unscoped) do
      errorCode(s.rpcCall("GetTask", id, scope)) shouldBe -32001
      errorCode(s.rpcCall("CancelTask", id, scope)) shouldBe -32001
      errorCode(s.send(userMessage(Seq(approve), taskId = Some(waiting("id").str)), scope)) shouldBe -32001
    ran.asScala shouldBe empty

    // the same contextId from another principal is another thread: no word of Alice's task, none of her history
    val bobs = task(s.send(userMessage(Seq(text("hi")), contextId = Some("shared")), bob))
    answerText(bobs) shouldBe "bob's"
    client.sent(1).collect { case u: UserMessage => u.content } shouldBe Vector("hi")

    answerText(task(s.send(userMessage(Seq(approve), taskId = Some(waiting("id").str)), alice))) shouldBe "shipped"
  }

  "A context's thread" should "be named for its scope, never by the bare contextId" in {
    val alice = A2aScope.Tenant(TenantId("acme"), Principal("alice"))
    A2aScope.Unscoped.threadId("c1").value shouldBe "a2a/c1"
    alice.threadId("c1").value should fullyMatch.regex("a2a/[0-9a-f]{16}/c1")
    // the digest itself: bytes above 0x7f, and one that needs its leading zero
    alice.threadId("c1").value shouldBe "a2a/e87691b23bd35a4d/c1"
    A2aScope.Tenant(TenantId("other"), Principal("alice")).threadId("c1").value shouldBe "a2a/03e57db0de1bfa9a/c1"
    alice.threadId("c1") shouldBe A2aScope.Tenant(TenantId("acme"), Principal("alice")).threadId("c1")
    alice.threadId("c1") should not be A2aScope.Tenant(TenantId("acme"), Principal("bob")).threadId("c1")
    alice.threadId("c1") should not be A2aScope.Tenant(TenantId("other"), Principal("alice")).threadId("c1")
  }

  "maxTasks" should "forget the oldest finished task" in {
    val client = ScriptedLLMClient.of(CompletionFixture.simple("a"), CompletionFixture.simple("b"))
    val s      = server(AgentFixture.plain(client), A2aOptions(maxTasks = 1))
    val first  = task(s.send(userMessage(Seq(text("one")))))
    val second = task(s.send(userMessage(Seq(text("two")))))
    errorCode(s.rpcCall("GetTask", ujson.Obj("id" -> first("id")))) shouldBe -32001
    state(s.rpcCall("GetTask", ujson.Obj("id" -> second("id")))("result")) shouldBe "TASK_STATE_COMPLETED"
  }

  it should "never forget a task that waits for input, and refuse a new task until one finishes" in {
    val client  = ScriptedLLMClient.of(calling(call("c1", "deploy", "prod")), CompletionFixture.simple("b"))
    val s       = server(approving(client), A2aOptions(maxTasks = 1))
    val waiting = task(s.send(userMessage(Seq(text("deploy")))))
    errorCode(s.send(userMessage(Seq(text("other"))))) shouldBe -32603
    state(s.rpcCall("GetTask", ujson.Obj("id" -> waiting("id")))("result")) shouldBe "TASK_STATE_INPUT_REQUIRED"

    s.rpcCall("CancelTask", ujson.Obj("id" -> waiting("id")))
    answerText(task(s.send(userMessage(Seq(text("other")))))) shouldBe "b"
  }

  private def tenant(id: String, user: String = "alice"): A2aScope = A2aScope.Tenant(TenantId(id), Principal(user))

  private def remembered(s: A2aServer, t: ujson.Value, scope: A2aScope): Boolean =
    s.rpcCall("GetTask", ujson.Obj("id" -> t("id")), scope).obj.contains("result")

  "maxTasksPerTenant" should "forget the tenant's own oldest finished task, whichever principal it belongs to" in {
    val client = ScriptedLLMClient.of(Seq("a", "b", "c", "d").map(CompletionFixture.simple(_))*)
    val s      = server(AgentFixture.plain(client), A2aOptions(maxTasksPerTenant = 2))
    val other  = task(s.send(userMessage(Seq(text("zero"))), tenant("other")))
    val first  = task(s.send(userMessage(Seq(text("one"))), tenant("acme", "bob")))
    val second = task(s.send(userMessage(Seq(text("two"))), tenant("acme")))
    val third  = task(s.send(userMessage(Seq(text("three"))), tenant("acme")))
    remembered(s, first, tenant("acme", "bob")) shouldBe false
    remembered(s, second, tenant("acme")) shouldBe true
    remembered(s, third, tenant("acme")) shouldBe true
    remembered(s, other, tenant("other")) shouldBe true
  }

  it should "refuse only the tenant whose tasks are all unfinished" in {
    val client = ScriptedLLMClient.of(calling(call("c1", "deploy", "prod")), CompletionFixture.simple("b"))
    val s      = server(approving(client), A2aOptions(maxTasksPerTenant = 1))
    state(task(s.send(userMessage(Seq(text("deploy"))), tenant("acme")))) shouldBe "TASK_STATE_INPUT_REQUIRED"
    errorCode(s.send(userMessage(Seq(text("more"))), tenant("acme", "bob"))) shouldBe -32603
    answerText(task(s.send(userMessage(Seq(text("hi"))), tenant("other")))) shouldBe "b"
  }

  it should "not limit an Unscoped server, which has maxTasks alone" in {
    val client = ScriptedLLMClient.of(CompletionFixture.simple("a"), CompletionFixture.simple("b"))
    val s      = server(AgentFixture.plain(client), A2aOptions(maxTasksPerTenant = 1))
    val first  = task(s.send(userMessage(Seq(text("one")))))
    val _      = task(s.send(userMessage(Seq(text("two")))))
    remembered(s, first, A2aScope.Unscoped) shouldBe true
  }

  "A full server" should "forget a finished task of the tenant that adds one before another tenant's" in {
    val client = ScriptedLLMClient.of(Seq("a", "b", "c", "d").map(CompletionFixture.simple(_))*)
    val s      = server(AgentFixture.plain(client), A2aOptions(maxTasks = 2))
    val other  = task(s.send(userMessage(Seq(text("one"))), tenant("other")))
    val mine   = task(s.send(userMessage(Seq(text("two"))), tenant("acme")))
    val next   = task(s.send(userMessage(Seq(text("three"))), tenant("acme")))
    remembered(s, other, tenant("other")) shouldBe true
    remembered(s, mine, tenant("acme")) shouldBe false

    // a tenant with no finished task of its own still gets a place
    val _ = task(s.send(userMessage(Seq(text("four"))), tenant("new")))
    remembered(s, other, tenant("other")) shouldBe false
    remembered(s, next, tenant("acme")) shouldBe true
  }

  "A throw while a task starts or resumes" should "not leave a record that fills the server" in {
    val throwing = new InputGuardrail:
      val name = "throwing"
      def validate(value: String) =
        if value == "boom" then throw new LinkageError("the guardrail is broken") else Right(value)
    val s = server(
      AgentFixture.built(
        Agent
          .builder("assistant", ScriptedLLMClient.of(CompletionFixture.simple("fine")))
          .withInputGuardrails(throwing)
      ),
      A2aOptions(maxTasks = 1)
    )

    a[LinkageError] should be thrownBy s.send(userMessage(Seq(text("boom")), Some("a")))
    state(task(s.send(userMessage(Seq(text("ok")), Some("b"))))) shouldBe "TASK_STATE_COMPLETED"
  }

  it should "leave a resumed task waiting for input, so it can be answered again" in {
    var broken = false
    val store = new ForwardingCheckpointer(new InMemoryCheckpointer):
      override def claim(threadId: ThreadId, request: ClaimRequest) =
        if broken then throw new LinkageError("the store is broken") else super.claim(threadId, request)
    val client = ScriptedLLMClient.of(calling(call("c1", "deploy", "prod")), CompletionFixture.simple("shipped"))
    val s = server(
      AgentFixture.built(
        Agent
          .builder("assistant", client)
          .withToolSet(SpecTools.set(deploy))
          .withMiddleware(new ApprovalMiddleware(request => Some(s"review ${request.call.id}")))
          .withRuntime(new GraphRuntime(store))
      )
    )
    val parked  = task(s.send(userMessage(Seq(text("deploy")), Some("c"))))
    val id      = parked("id").str
    val approve = answers(interrupts(parked).head("id").str -> ujson.Obj("decision" -> "approve"))
    def answer  = s.send(userMessage(Seq(approve), Some("c"), Some(id)))

    broken = true
    a[LinkageError] should be thrownBy answer
    state(s.rpcCall("GetTask", ujson.Obj("id" -> id))("result")) shouldBe "TASK_STATE_INPUT_REQUIRED"
    broken = false
    state(task(answer)) shouldBe "TASK_STATE_COMPLETED"
  }
