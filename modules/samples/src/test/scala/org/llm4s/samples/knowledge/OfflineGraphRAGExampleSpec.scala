package org.llm4s.samples.knowledge

import org.llm4s.knowledgegraph.graphrag.GraphRAGMode
import org.llm4s.llmconnect.model.{ MessageRole, UserMessage }
import org.scalatest.LoneElement
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

class OfflineGraphRAGExampleSpec extends AnyFunSuite with Matchers with LoneElement {

  private val Fintech = Set("alice", "bob", "fintech")
  private val Bank    = Set("carol", "dave", "bank")

  private lazy val report =
    OfflineGraphRAGExample.run().fold(error => fail(error.formatted), identity)

  test("detectCommunities finds the two clusters") {
    report.communities.allCommunities.map(_.nodeIds).toSet shouldBe Set(Fintech, Bank)
  }

  test("summarizeCommunities gives each cluster the summary written for it") {
    report.summarized.allCommunities.map(c => c.nodeIds -> c.summary).toMap shouldBe Map(
      Fintech -> Some(OfflineGraphRAGExample.FintechSummary),
      Bank    -> Some(OfflineGraphRAGExample.BankSummary)
    )
  }

  test("globalSearch answers with the scripted reduced answer, from a partial answer per ranked community") {
    report.global.answer shouldBe OfflineGraphRAGExample.GlobalAnswer
    report.global.rankedCommunities.map(_._1.nodeIds) shouldBe Seq(Fintech, Bank)
    report.global.rankedCommunities.map(_._2).foreach(_ should be > 0.0)
    report.global.partialAnswers.map(_._1) shouldBe report.global.rankedCommunities.map(_._1.id)
  }

  test("localSearch starts at Alice and stays in her cluster") {
    report.local.answer shouldBe OfflineGraphRAGExample.LocalAnswer
    report.local.seedNodeIds should contain("alice")
    report.local.visitedNodeIds should not be empty
    report.local.visitedNodeIds.toSet.subsetOf(Fintech) shouldBe true
  }

  test("route picks Global for the broad question and Local for the one naming Alice") {
    report.globalRoute shouldBe GraphRAGMode.Global
    report.localRoute shouldBe GraphRAGMode.Local
  }

  test("the model is shown Alice's cluster, and only hers, for the local answer") {
    val client = OfflineGraphRAGExample.script
    OfflineGraphRAGExample.run(client).isRight shouldBe true

    val localPrompts = client.calls.map(_._1).filter { conversation =>
      conversation.messages.exists(m => m.role == MessageRole.System && m.content.contains("local graph neighborhood"))
    }
    val prompt = localPrompts.loneElement.messages.collect { case user: UserMessage => user.content }.mkString("\n")
    prompt should include("alice")
    prompt should include("bob")
    prompt should include("fintech")
    (prompt should not).include("carol")
    (prompt should not).include("bank")
  }

  test("the output is the same on every run") {
    val first  = OfflineGraphRAGExample.render(report)
    val second = OfflineGraphRAGExample.run().map(OfflineGraphRAGExample.render).fold(e => fail(e.formatted), identity)
    second shouldBe first
  }
}
