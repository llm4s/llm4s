package org.llm4s.agent.graph.postgres

import org.llm4s.it.tags.Docker
import org.llm4s.javaapi.{ FakeLlmClient, JCheckpointers, Llm4s }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.jdk.CollectionConverters.*
import scala.util.Using

/**
 * `JCheckpointers.postgres` (#4499) on a real server: it connects with the URL, user and password it is given, keeps an
 * agent's conversation in the schema it is given, and a store opened later continues the conversation by its id.
 *
 * Tier 2 (`@Docker`): see [[PgCheckpointerDb]].
 */
@Docker
class JCheckpointersPostgresSpec extends AnyFlatSpec with Matchers {

  /** One process: a store of its own, one turn of `chat-1`, and the whole conversation after it. */
  private def oneProcess(schema: String, query: String, answer: String): Seq[String] = {
    val db = PgCheckpointerDb
    Using.resource(JCheckpointers.postgres(db.jdbcUrl, db.user, db.password, schema).get()) { store =>
      val client = FakeLlmClient.replying(answer).client()
      val agent  = Llm4s.agentBuilder("support", client).checkpointer(store.checkpointer()).build().get()
      agent.run("chat-1", query).get().messages().asScala.map(_.content).toSeq
    }
  }

  "JCheckpointers.postgres" should "continue a conversation by its id from a store opened later" in {
    PgCheckpointerDb.require()
    val (schema, other) = (PgCheckpointerDb.freshSchema(), PgCheckpointerDb.freshSchema())
    try {
      oneProcess(schema, "one", "first") shouldBe Seq("one", "first")
      oneProcess(schema, "two", "second") shouldBe Seq("one", "first", "two", "second")
      // the schema is the one named: another schema knows nothing of the conversation
      oneProcess(other, "three", "third") shouldBe Seq("three", "third")
    } finally Seq(schema, other).foreach(PgCheckpointerDb.dropSchema)
  }
}
