package org.llm4s.caliban

import org.llm4s.agent.{ Agent, AgentStatus }
import org.llm4s.agent.graph.middleware.ApprovalMiddleware
import org.llm4s.caliban.Fixtures.LibraryApi
import org.llm4s.llmconnect.model.ToolMessage
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }
import org.llm4s.toolapi.ToolRegistry
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** End-to-end specs running an LLM4S Agent against a Caliban API with a scripted model: no network, no API key. */
class CalibanToolsAgentSpec extends AnyFlatSpec with Matchers with EitherValues {

  "an agent" should "call a Caliban field tool and read its result" in {
    val lib = new LibraryApi()
    val client = ScriptedLLMClient.sequence(
      Reply.toolCall("get_book", """{"id":"b1"}"""),
      Reply.text("Notes on the Analytical Engine was published in 1843.")
    )

    val result = (for {
      registry <- CalibanTools.registry(lib.api, CalibanTools.query("get_book", "book"))
      agent    <- Agent.builder("library", client).withTools(registry).build()
      result   <- agent.run("When was book b1 published?")
    } yield result).value

    result.answer shouldBe Some("Notes on the Analytical Engine was published in 1843.")
    val toolResults = client.calls(1).messages.collect { case t: ToolMessage => ujson.read(t.content) }
    toolResults.head("title").str shouldBe "Notes on the Analytical Engine"
  }

  it should "call graphql_query and observe a tool error when a query exceeds maxDepth" in {
    val lib = new LibraryApi()
    val client = ScriptedLLMClient.sequence(
      Reply.toolCall("graphql_query", """{"query":"query { books { author { books { title } } } }"}"""),
      Reply.toolCall("graphql_query", """{"query":"query { bookCount }"}"""),
      Reply.text("There are 3 books.")
    )

    val result = (for {
      qTool    <- CalibanTools.queryTool(lib.api, CalibanOptions.default.withMaxDepth(2))
      registry <- ToolRegistry.of(Seq(qTool))
      agent    <- Agent.builder("library", client).withTools(registry).build()
      result   <- agent.run("How many books are in the catalog?")
    } yield result).value

    result.answer shouldBe Some("There are 3 books.")
    val firstError = client
      .calls(1)
      .messages
      .collect { case t: ToolMessage => ujson.read(t.content)("error").str }
      .mkString
    firstError should include("too deep")

    val secondResult = client
      .calls(2)
      .messages
      .collect { case t: ToolMessage => ujson.read(t.content) }
      .last
    secondResult("bookCount").num.toInt shouldBe 3
  }

  it should "ask for approval before running a Caliban mutation field tool" in {
    val lib     = new LibraryApi()
    val getTool = CalibanTools.query("get_book", "book")
    val delTool = CalibanTools.mutation("delete_book", "deleteBook")
    val gated   = CalibanTools.requiringApproval(getTool, delTool)
    val client = ScriptedLLMClient.sequence(
      Reply.toolCall("delete_book", """{"id":"b1"}"""),
      Reply.text("Book b1 has been deleted.")
    )
    val approval = new ApprovalMiddleware(call => Option.when(gated(call.spec.name))("deletes a book"))
    val outcome = for {
      registry  <- CalibanTools.registry(lib.api, CalibanOptions.default.withAllowMutations(true), getTool, delTool)
      agent     <- Agent.builder("library", client).withTools(registry).withMiddleware(approval).build()
      suspended <- agent.run("Delete book b1")
    } yield (agent, suspended)
    val (agent, suspended) = outcome.value

    suspended.status shouldBe a[AgentStatus.Suspended]
    lib.mutationCalls.get() shouldBe 0

    val answers = suspended.status match {
      case AgentStatus.Suspended(s) => s.approvals.map((id, _) => suspended.approve(id)).toMap
      case other                    => fail(s"expected a suspension, got $other")
    }
    val resumed = agent.resume(suspended.threadId, answers).value
    resumed.answer shouldBe Some("Book b1 has been deleted.")
    lib.mutationCalls.get() shouldBe 1
  }
}
