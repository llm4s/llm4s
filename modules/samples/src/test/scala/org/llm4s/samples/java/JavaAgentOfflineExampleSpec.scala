package org.llm4s.samples.java

import org.llm4s.javaapi.{ AgentStatusKind, FakeLlmClient, JMessage }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.jdk.CollectionConverters.*

class JavaAgentOfflineExampleSpec extends AnyFlatSpec with Matchers {

  "JavaAgentOfflineExample" should "continue the same thread and block oversized input before a third model call" in {
    val firstAnswer = """{"answer":"Use the password reset link."}"""
    val nextAnswer  = """{"answer":"Check your spam folder."}"""
    val question    = "How do I reset my password?"
    val followUp    = "What if the reset email never arrives?"
    val fake        = FakeLlmClient.replying(firstAnswer, nextAnswer)

    try {
      val turns = JavaAgentOfflineExample.runTurns(fake).asScala.toList

      turns.map(_.status().kind()) shouldBe List(
        AgentStatusKind.COMPLETED,
        AgentStatusKind.COMPLETED,
        AgentStatusKind.BLOCKED
      )

      val first   = turns(0)
      val next    = turns(1)
      val blocked = turns(2)

      first.answer().orElseThrow() shouldBe firstAnswer
      next.answer().orElseThrow() shouldBe nextAnswer
      next.threadId() shouldBe first.threadId()

      (next.messages().asScala.toList should contain).inOrder(
        JMessage.user(question),
        JMessage.assistant(firstAnswer),
        JMessage.user(followUp)
      )

      blocked.status().guardrail().orElseThrow() shouldBe "LengthCheck"
      fake.callCount() shouldBe 2
      fake.prompts().asScala.toList shouldBe List(question, followUp)
    } finally fake.client().close()
  }
}
