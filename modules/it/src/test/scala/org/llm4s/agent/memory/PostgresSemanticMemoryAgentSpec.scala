package org.llm4s.agent.memory

import org.llm4s.agent.Agent
import org.llm4s.agent.graph.{ RunConfig, TenantId, ThreadId }
import org.llm4s.agent.harness.memory.{ MemoryRecall, SemanticMemoryMiddleware }
import org.llm4s.agent.memory.testkit.MemoryContractCases
import org.llm4s.it.Tier
import org.llm4s.it.tags.Docker
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.SystemMessage
import org.llm4s.security.Secret
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }
import org.llm4s.types.Result
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.sql.DriverManager
import java.util.Locale
import scala.util.Try

/**
 * Semantic memory on a real vector store, through a full `Agent` run (#1002): `SemanticMemoryMiddleware` over
 * [[PostgresMemoryStore]] (pgvector), embedding with [[PostgresSemanticMemoryAgentSpec.KeywordEmbedding]], a
 * deterministic bag-of-words embedding, so nearness is decided by shared words and the suite needs no model server.
 * The chat model is a `ScriptedLLMClient`, so every assertion is on what was stored, searched and shown to the model.
 *
 * It checks that what one turn records is recalled by vector search into a later turn's system prompt; that one
 * tenant (or user) never sees another's memories; and that memories outlive the middleware and store that wrote them,
 * so a new agent over the same table recalls them. `PostgresMemoryStoreSpec` and the store contracts test the store
 * alone. The store has no recency scoring (search ranks by similarity only), so recency is not checked here.
 *
 * Tier 2 (`@Docker`): CI's `Integration Tests` job runs it (`sbt testIntegration`) against its pgvector service.
 * Locally it is cancelled unless `POSTGRES_TEST_ENABLED=true`; see `PostgresMemoryStoreSpec` for the docker command
 * and the connection variables. Each case works in a table of its own, dropped afterwards.
 */
@Docker
class PostgresSemanticMemoryAgentSpec extends AnyFlatSpec with Matchers with EitherValues {
  import PostgresSemanticMemoryAgentSpec.KeywordEmbedding

  private def isEnabled = sys.env.get("POSTGRES_TEST_ENABLED").exists(_.toBoolean)

  private def config(table: String, tenant: Option[String]) = PostgresMemoryStore.Config(
    host = sys.env.getOrElse("POSTGRES_HOST", "localhost"),
    port = sys.env.getOrElse("POSTGRES_PORT", "5432").toInt,
    database = sys.env.getOrElse("POSTGRES_DB", "postgres"),
    user = sys.env.getOrElse("POSTGRES_USER", "postgres"),
    password = Secret(sys.env.getOrElse("POSTGRES_PASSWORD", "password")),
    tableName = table,
    maxPoolSize = 2,
    tenant = tenant
  )

  private def open(table: String, tenant: Option[String]): Result[PostgresMemoryStore] =
    PostgresMemoryStore(config(table, tenant), Some(KeywordEmbedding))

  /** `body` with a fresh table name; the table and its applied-write and fence tables are dropped afterwards. */
  private def withTable[A](body: String => A): A = {
    Tier.require(isEnabled, "POSTGRES_TEST_ENABLED=true not set")
    val table = s"test_semantic_${java.util.UUID.randomUUID().toString.replace("-", "").take(16)}"
    MemoryContractCases.after {
      Try {
        val c    = config(table, None)
        val conn = DriverManager.getConnection(c.jdbcUrl, c.user, c.password.reveal)
        MemoryContractCases.after(conn.close()) {
          val st = conn.createStatement()
          Seq("", "_applied", "_fences").foreach(suffix => st.execute(s"DROP TABLE IF EXISTS $table$suffix"))
          st.close()
        }
      }: Unit
    }(body(table))
  }

  /** A middleware whose tenants each get their own store over `table`, scoped to the tenant. */
  private def middleware(table: String): SemanticMemoryMiddleware =
    new SemanticMemoryMiddleware(
      stores = tenant => open(table, tenant.map(_.value)),
      manager = (store, _: LLMClient) => SimpleMemoryManager.withStore(store),
      client = ScriptedLLMClient.always(Reply.text("unused")),
      recall = Some(MemoryRecall(maxRecallTokens = 512))
    )

  private def agent(client: LLMClient, memory: SemanticMemoryMiddleware): Agent =
    Agent.builder("assistant", client).withMiddleware(memory).build().value

  private def as(tenant: String): RunConfig = RunConfig().withTenantId(TenantId(tenant))

  /** The system prompt of the scripted client's `call`th model call (0-based). */
  private def systemPrompt(client: ScriptedLLMClient, call: Int): String =
    client.calls(call).messages.collectFirst { case s: SystemMessage => s.content }.getOrElse("")

  "A memory manager over pgvector" should "find the recorded fact nearest a query among five" in withTable { table =>
    val store = open(table, None).value
    MemoryContractCases.after(store.close()) {
      val facts = Seq(
        "My favourite colour is teal",
        "My dog is called Rex",
        "I live in Lisbon",
        "I work as a carpenter",
        "My birthday falls in March"
      )
      val manager = facts.foldLeft[MemoryManager](SimpleMemoryManager.withStore(store)) { (m, fact) =>
        m.recordUserFact(fact, Some("user-a"), Some(0.8)).value
      }
      manager.stats.value.totalMemories shouldBe 5L
      store.search("what is my favourite colour", 1, MemoryFilter.All).value.map(_.memory.content) shouldBe
        Seq("My favourite colour is teal")
      store.search("where does the dog Rex sleep", 1, MemoryFilter.All).value.map(_.memory.content) shouldBe
        Seq("My dog is called Rex")
      manager.getRelevantContext("favourite colour").value should include("My favourite colour is teal")
    }
  }

  it should "keep one user's facts out of another's user context" in withTable { table =>
    val store = open(table, None).value
    MemoryContractCases.after(store.close()) {
      val manager = SimpleMemoryManager
        .withStore(store)
        .recordUserFact("Alice prefers tea", Some("alice"), None)
        .flatMap(_.recordUserFact("Bob prefers coffee", Some("bob"), None))
        .value
      val alice = manager.getUserContext(Some("alice")).value
      alice should include("Alice prefers tea")
      (alice should not).include("Bob")
      (manager.getUserContext(Some("bob")).value should not).include("Alice")
    }
  }

  "An agent with SemanticMemoryMiddleware over pgvector" should
    "show what turn 1 recorded in turn 3's prompt, after an unrelated turn 2" in withTable { table =>
      val memory = middleware(table)
      MemoryContractCases.after(memory.close()) {
        val client = ScriptedLLMClient.sequence(
          Reply.text("Noted."),
          Reply.text("Lisbon is sunny today."),
          Reply.text("Your favourite colour is teal.")
        )
        val assistant = agent(client, memory)
        assistant.run(ThreadId("turn-1"), "My favourite colour is teal", as("alice")).value
        assistant.run(ThreadId("turn-2"), "What is the weather in Lisbon", as("alice")).value
        val third =
          assistant.run(ThreadId("turn-3"), "What is my favourite colour", as("alice")).value
        third.answer shouldBe Some("Your favourite colour is teal.")
        // turn 1 recalled nothing; turn 3 recalled turn 1's fact and turn 2's exchange from the store
        (systemPrompt(client, 0) should not).include("teal")
        systemPrompt(client, 2) should include("My favourite colour is teal")
        systemPrompt(client, 2) should include("Lisbon")
        // each turn recorded its query and its answer
        memory.withStore(Some(TenantId("alice")))(_.count()).value shouldBe 6L
      }
    }

  it should "keep one tenant's memories out of another tenant's turns, in one table" in withTable { table =>
    val memory = middleware(table)
    MemoryContractCases.after(memory.close()) {
      val client    = ScriptedLLMClient.sequence(Reply.text("Noted."), Reply.text("I do not know."))
      val assistant = agent(client, memory)
      assistant.run(ThreadId("alice-1"), "My secret word is marmalade", as("alice")).value
      assistant.run(ThreadId("bob-1"), "What is my secret word", as("bob")).value
      (systemPrompt(client, 1) should not).include("marmalade")
      memory
        .withStore(Some(TenantId("bob")))(_.search("secret word marmalade", 10, MemoryFilter.All))
        .value
        .map(
          _.memory.content
        ) should contain only ("What is my secret word", "I do not know.")
    }
  }

  it should "let a new agent and middleware recall what an earlier one recorded" in withTable { table =>
    val first = middleware(table)
    MemoryContractCases.after(first.close()) {
      agent(ScriptedLLMClient.sequence(Reply.text("Noted.")), first)
        .run(ThreadId("first-1"), "My train leaves from platform nine", as("carol"))
        .value
    }
    // the first middleware is closed, and with it the store it opened: only the table remains
    val second = middleware(table)
    MemoryContractCases.after(second.close()) {
      val client = ScriptedLLMClient.sequence(Reply.text("Platform nine."))
      agent(client, second).run(ThreadId("second-1"), "Which platform does my train leave from", as("carol")).value
      systemPrompt(client, 0) should include("My train leaves from platform nine")
    }
  }
}

object PostgresSemanticMemoryAgentSpec {

  /**
   * A deterministic embedding: each word (lower-cased letters and digits) adds 1 to one of 256 buckets, then the
   * vector is normalised. Texts that share words are near; texts that share none are orthogonal.
   */
  object KeywordEmbedding extends EmbeddingService {
    val dimensions: Int = 256

    def embed(text: String): Result[Array[Float]] = {
      val v = new Array[Float](dimensions)
      text.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+").filter(_.nonEmpty).foreach { w =>
        val i = Math.floorMod(w.hashCode, dimensions)
        v(i) = v(i) + 1f
      }
      val norm = math.sqrt(v.map(x => x * x).sum.toDouble).toFloat
      // an empty text gets a fixed unit vector, never all zeros, which pgvector's cosine cannot compare
      if (norm == 0f) { v(0) = 1f; Right(v) }
      else Right(v.map(_ / norm))
    }

    def embedBatch(texts: Seq[String]): Result[Seq[Array[Float]]] =
      texts.foldLeft[Result[Vector[Array[Float]]]](Right(Vector.empty))((acc, t) =>
        acc.flatMap(vs => embed(t).map(vs :+ _))
      )
  }
}
