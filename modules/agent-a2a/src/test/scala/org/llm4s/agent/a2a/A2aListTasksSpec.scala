package org.llm4s.agent.a2a

import org.llm4s.agent.{ Agent, AgentFixture, CompletionFixture, ScriptedLLMClient, SpecTools }
import org.llm4s.agent.SpecTools.{ call, calling }
import org.llm4s.agent.graph.{ Principal, TenantId }
import org.llm4s.agent.graph.middleware.ApprovalMiddleware
import org.llm4s.agent.graph.tool.{ ToolContent, ToolOutcome }
import org.llm4s.testutil.TestTimeLimit
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant
import scala.concurrent.duration.DurationInt

/** `ListTasks`: order, filters, paging, artifacts, and whose tasks a caller sees. */
class A2aListTasksSpec extends AnyFlatSpec with TestTimeLimit with Matchers:

  import A2aTestSupport._

  private def answering(answers: Int): A2aServer =
    server(AgentFixture.plain(ScriptedLLMClient.of((1 to answers).map(n => CompletionFixture.simple(s"a$n"))*)))

  /** A server whose first turn waits for an approval; the ones after it, and the approved one, answer. */
  private def approving(options: A2aOptions = A2aOptions.default): A2aServer =
    val deploy = SpecTools.tool("deploy")((_, _) => ToolOutcome.success(ToolContent.Json(ujson.Str("ok"))))
    val client = ScriptedLLMClient.of(
      calling(call("c1", "deploy", "prod")),
      CompletionFixture.simple("second"),
      CompletionFixture.simple("shipped")
    )
    server(
      AgentFixture.built(
        Agent
          .builder("assistant", client)
          .withToolSet(SpecTools.set(deploy))
          .withMiddleware(new ApprovalMiddleware(_ => Some("review")))
      ),
      options
    )

  extension (s: A2aServer)
    private def list(params: (String, ujson.Value)*): ujson.Value =
      s.rpcCall("ListTasks", ujson.Obj.from(params))("result")
    private def run(message: String, contextId: Option[String] = None): ujson.Value =
      task(s.send(userMessage(Seq(text(message)), contextId)))

  private def ids(listed: ujson.Value): Vector[String] = listed("tasks").arr.map(_("id").str).toVector

  "ListTasks" should "list the tasks as GetTask has them, the latest updated first" in {
    val s = answering(3)
    s.list() shouldBe ujson.Obj("tasks" -> ujson.Arr(), "nextPageToken" -> "", "pageSize" -> 50, "totalSize" -> 0)

    val done   = (1 to 3).map(n => s.run(s"q$n"))
    val listed = s.list("includeArtifacts" -> true)
    listed("tasks").arr.toVector shouldBe done.reverse
    listed("totalSize").num shouldBe 3
    listed("nextPageToken").str shouldBe ""
  }

  it should "leave artifacts out unless asked, and then list a task without any as having none" in {
    val s = approving()
    s.run("deploy")
    s.run("other")
    s.list()("tasks").arr.foreach(_.obj.contains("artifacts") shouldBe false)
    s.list("includeArtifacts" -> false)("tasks").arr.foreach(_.obj.contains("artifacts") shouldBe false)

    val Seq(second, waiting) = s.list("includeArtifacts" -> true)("tasks").arr.toSeq: @unchecked
    answerText(second) shouldBe "second"
    waiting("artifacts") shouldBe ujson.Arr()
  }

  it should "page through every task once, saying on the last page that there are no more" in {
    val s   = answering(5)
    val all = (1 to 5).map(n => s.run(s"q$n")("id").str).toVector.reverse

    val first = s.list("pageSize" -> 2)
    ids(first) shouldBe all.take(2)
    first("pageSize").num shouldBe 2
    first("totalSize").num shouldBe 5
    val second = s.list("pageSize" -> 2, "pageToken" -> first("nextPageToken"))
    ids(second) shouldBe all.slice(2, 4)
    second("totalSize").num shouldBe 5
    val last = s.list("pageSize" -> 2, "pageToken" -> second("nextPageToken"))
    ids(last) shouldBe all.drop(4)
    last("nextPageToken").str shouldBe ""

    // a page that ends exactly at the last task is the last one
    s.list("pageSize" -> 5)("nextPageToken").str shouldBe ""
    // an empty token is one that is not set
    ids(s.list("pageToken" -> "")) shouldBe all
  }

  it should "move a task to the front when its status changes, and repeat none on the next page" in {
    val s       = approving()
    val waiting = s.run("deploy")
    val other   = s.run("other")
    val first   = s.list("pageSize" -> 1)
    ids(first) shouldBe Vector(other("id").str)

    val approve = answers(interrupts(waiting).head("id").str -> ujson.Obj("decision" -> "approve"))
    state(task(s.send(userMessage(Seq(approve), taskId = Some(waiting("id").str))))) shouldBe "TASK_STATE_COMPLETED"
    ids(s.list("pageSize" -> 1, "pageToken" -> first("nextPageToken"))) shouldBe empty
    ids(s.list()) shouldBe Vector(waiting("id").str, other("id").str)
  }

  it should "filter by context, by status and by the time of the status" in {
    val s       = approving()
    val waiting = s.run("deploy", Some("one"))
    val other   = s.run("other", Some("two"))

    ids(s.list("contextId" -> "one")) shouldBe Vector(waiting("id").str)
    ids(s.list("contextId" -> "three")) shouldBe empty
    ids(s.list("contextId" -> "")) should have size 2
    ids(s.list("status" -> "TASK_STATE_INPUT_REQUIRED")) shouldBe Vector(waiting("id").str)
    ids(s.list("status" -> "TASK_STATE_COMPLETED", "contextId" -> "one")) shouldBe empty
    ids(s.list("status" -> "TASK_STATE_AUTH_REQUIRED")) shouldBe empty
    ids(s.list("status" -> "TASK_STATE_UNSPECIFIED")) should have size 2
    s.list("status" -> "TASK_STATE_COMPLETED", "pageSize" -> 1)("totalSize").num shouldBe 1

    // at that time or later
    val at = other("status")("timestamp").str
    ids(s.list("statusTimestampAfter" -> at)) shouldBe Vector(other("id").str)
    ids(s.list("statusTimestampAfter" -> waiting("status")("timestamp"))) should have size 2
    ids(s.list("statusTimestampAfter" -> Instant.parse(at).plusNanos(1000).toString)) shouldBe empty
  }

  it should "refuse a filter or page it cannot read, and take null as not set" in {
    val s = answering(1)
    s.run("q")
    Seq[(String, ujson.Value)](
      "contextId"            -> 5,
      "status"               -> "completed",
      "status"               -> "",
      "statusTimestampAfter" -> "yesterday",
      "pageSize"             -> 0,
      "pageSize"             -> 101,
      "pageSize"             -> 1.5,
      "pageSize"             -> "0",
      "pageSize"             -> "101",
      "pageSize"             -> "x",
      "pageSize"             -> 3e10,
      "pageToken"            -> "abc",
      "pageToken"            -> 5,
      "includeArtifacts"     -> "yes",
      "historyLength"        -> -5,
      "historyLength"        -> "x",
      "historyLength"        -> 3e10
    ).foreach(p => withClue(p)(errorCode(s.rpcCall("ListTasks", ujson.Obj.from(Seq(p)))) shouldBe -32602))

    val names =
      Seq("contextId", "status", "statusTimestampAfter", "pageSize", "pageToken", "includeArtifacts", "historyLength")
    ids(s.list(names.map(_ -> ujson.Null)*)) should have size 1
    s.list("pageSize" -> 100)("pageSize").num shouldBe 100
    s.list("pageSize" -> "100", "historyLength" -> "5")("pageSize").num shouldBe 100
    // any whole number is a time, so a token that no page gave lists from there and is not an error
    ids(s.list("pageToken" -> Long.MinValue.toString)) shouldBe empty
    ids(s.list("pageToken" -> Long.MaxValue.toString)) should have size 1
  }

  it should "list and count only the tasks of the caller's tenant and principal" in {
    val s     = answering(2)
    val alice = A2aScope.Tenant(TenantId("acme"), Principal("alice"))
    val bob   = A2aScope.Tenant(TenantId("acme"), Principal("bob"))
    val other = A2aScope.Tenant(TenantId("other"), Principal("alice"))
    val hers  = task(s.send(userMessage(Seq(text("q")), contextId = Some("shared")), alice))
    val his   = task(s.send(userMessage(Seq(text("q")), contextId = Some("shared")), bob))

    def seen(scope: A2aScope): (Vector[String], Double) =
      val listed = s.rpcCall("ListTasks", ujson.Obj("contextId" -> "shared"), scope)("result")
      ids(listed) -> listed("totalSize").num
    seen(alice) shouldBe Vector(hers("id").str)   -> 1
    seen(bob) shouldBe Vector(his("id").str)      -> 1
    seen(other) shouldBe Vector.empty             -> 0
    seen(A2aScope.Unscoped) shouldBe Vector.empty -> 0
  }

  it should "list a task that waited too long for input as canceled" in {
    val s = approving(A2aOptions(inputTimeout = 1.milli))
    s.run("deploy")
    Thread.sleep(20)
    ids(s.list("status" -> "TASK_STATE_INPUT_REQUIRED")) shouldBe empty
    s.list("status" -> "TASK_STATE_CANCELED")("totalSize").num shouldBe 1
  }

  "A task whose run has not started" should "not be listed" in {
    val store = new TaskStore(10, 10, 1.hour)
    val scope = A2aScope.Unscoped
    store.reserve(new TaskRecord("t", "c", scope.threadId("c"), scope)) shouldBe true
    TaskQuery.of(ujson.Obj()).map(store.list(_, scope)("totalSize").num) shouldBe Right(0)
  }

  "Tasks updated at the same moment" should "each have a time of their own, so that no page skips one" in {
    val store = new TaskStore(1000, 1000, 1.hour)
    val scope = A2aScope.Unscoped
    val all   = (1 to 1000).map(n => new TaskRecord(s"t$n", "c", scope.threadId("c"), scope)).toVector
    all.foreach(t => store.reserve(t) shouldBe true)
    all.foreach(store.settle(_, TaskState.Completed, None, None, Vector.empty))
    all.map(_.updated).distinct should have size 1000

    def pages(token: String): Vector[String] =
      val params = ujson.Obj("pageSize" -> 100, "pageToken" -> token)
      val page   = TaskQuery.of(params).map(store.list(_, scope)).fold(e => fail(e.toString), identity)
      val next   = page("nextPageToken").str
      ids(page) ++ (if next.isEmpty then Vector.empty else pages(next))
    pages("") shouldBe all.reverse.map(_.id)
  }

  "An accepted answer" should "give its task the time it went back to work" in {
    val s       = approving()
    val waiting = s.run("deploy")
    val approve = answers(interrupts(waiting).head("id").str -> ujson.Obj("decision" -> "approve"))
    val message = userMessage(Seq(approve), taskId = Some(waiting("id").str))
    val working = events(s.handle(rpc("SendStreamingMessage", sendParams(message)), A2aScope.Unscoped)).head
    val status  = working("result")("task")("status")
    status("state").str shouldBe "TASK_STATE_WORKING"
    Instant.parse(status("timestamp").str).isAfter(Instant.parse(waiting("status")("timestamp").str)) shouldBe true
  }

  "A refused answer" should "leave its task's status, and the time of it, as they were" in {
    val s       = approving()
    val waiting = s.run("deploy")
    errorCode(s.send(userMessage(Seq(text("go ahead")), taskId = Some(waiting("id").str)))) shouldBe -32602
    s.rpcCall("GetTask", ujson.Obj("id" -> waiting("id")))("result") shouldBe waiting
  }
