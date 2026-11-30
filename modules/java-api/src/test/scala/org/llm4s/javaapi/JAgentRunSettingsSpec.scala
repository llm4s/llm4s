package org.llm4s.javaapi

import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.testutil.TestTimeLimit

import org.llm4s.agent.graph.GraphError
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model._
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.{ Duration, Instant }
import java.util.concurrent.locks.LockSupport

/** #3409: an agent's turns and continuations run under the tenant, principal and budgets set on it. */
class JAgentRunSettingsSpec extends AnyFlatSpec with TestTimeLimit with Matchers {

  private def client(answer: String, parkMillis: Long = 0L): LLMClient = new LLMClient {
    override def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] = {
      if (parkMillis > 0) {
        val until = System.nanoTime() + parkMillis * 1000000L
        while (!Thread.currentThread().isInterrupted && System.nanoTime() < until) LockSupport.parkNanos(10000000L)
      }
      Right(Completion(id = "id", created = Instant.EPOCH, model = ModelName("m"), message = AssistantMessage(answer)))
    }
    override def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] = complete(conversation, options)
    override def contextWindow: Int     = 4096
    override def reserveCompletion: Int = 512
  }

  private def refusedForTenant[A](result: LlmResult[A]): Boolean =
    result.isFailure && result.getError().error.isInstanceOf[GraphError.TenantMismatch]

  "withTenant" should "run every turn under its tenant, so another tenant cannot continue, resume or forget the thread" in {
    val agent = Llm4s.createAgent(Llm4s.wrapClient(client("ok")))
    val a     = agent.withTenant("tenant-a")
    val b     = agent.withTenant("tenant-b")
    val first = a.run("hi").get()
    a.continueConversation(first, "again").isSuccess shouldBe true
    refusedForTenant(b.continueConversation(first, "steal")) shouldBe true
    refusedForTenant(agent.continueConversation(first, "steal")) shouldBe true
    refusedForTenant(b.recover(first.threadId)) shouldBe true
    refusedForTenant(b.forget(first)) shouldBe true
    refusedForTenant(
      b.stream(
        first.threadId,
        "steal",
        new AgentStreamListener { def onEvent(event: org.llm4s.agent.graph.StreamEvent): Unit = () }
      )
    ) shouldBe true
    // the tenant's own agent still holds the thread
    a.forget(first).isSuccess shouldBe true
  }

  it should "keep the agent's conversations, executor and other settings" in {
    val agent = Llm4s.createAgent(Llm4s.wrapClient(client("ok"))).withPrincipal("alice").withTenant("t")
    val first = agent.run("hi").get()
    agent.withTenant("t").continueConversation(first, "again").isSuccess shouldBe true
  }

  it should "refuse a null or blank tenant or principal" in {
    val agent = Llm4s.createAgent(Llm4s.wrapClient(client("ok")))
    a[NullPointerException] should be thrownBy agent.withTenant(null)
    an[IllegalArgumentException] should be thrownBy agent.withTenant(" ")
    a[NullPointerException] should be thrownBy agent.withPrincipal(null)
    an[IllegalArgumentException] should be thrownBy agent.withPrincipal("")
  }

  "withTimeout" should "bound each turn's run" in {
    val agent =
      Llm4s.createAgent(Llm4s.wrapClient(client("late", parkMillis = 10000L))).withTimeout(Duration.ofMillis(200))
    val result = agent.run("hi")
    result.isFailure shouldBe true
    result.getError().error shouldBe a[GraphError.DeadlineExceeded]
  }

  it should "refuse a zero, negative or null timeout and a token budget below 1" in {
    val agent = Llm4s.createAgent(Llm4s.wrapClient(client("ok")))
    an[IllegalArgumentException] should be thrownBy agent.withTimeout(Duration.ZERO)
    an[IllegalArgumentException] should be thrownBy agent.withTimeout(Duration.ofSeconds(-1))
    a[NullPointerException] should be thrownBy agent.withTimeout(null)
    an[IllegalArgumentException] should be thrownBy agent.withMaxTokens(0L)
  }

  it should "run a turn within a token budget of at least 1" in {
    val agent = Llm4s.createAgent(Llm4s.wrapClient(client("ok"))).withMaxTokens(100_000L)
    agent.run("q").get().answer.get shouldBe "ok"
  }
}
