package org.llm4s.samples.rag

import org.llm4s.llmconnect.model.UserMessage
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class OfflineRAGASExampleSpec extends AnyFlatSpec with Matchers {

  "The offline RAGAS example" should "give the same four scores from its scripted judge" in {
    val scores = OfflineRAGASExample.evaluate(OfflineRAGASExample.judge()).map { (label, result) =>
      result.map(r => (label, r.metricName, r.score))
    }

    scores shouldBe Seq(
      Right(("Faithful answer", "faithfulness", 1.0)),
      Right(("Faithful answer", "context_precision", 1.0)),
      Right(("Unsupported claim", "faithfulness", 0.5)),
      Right(("Unsupported claim", "context_precision", 1.0 / 3))
    )
  }

  it should "show the judge the retrieved contexts inside <context> tags" in {
    val judge = OfflineRAGASExample.judge()
    OfflineRAGASExample.evaluate(judge)

    val prompts = judge.calls.flatMap((conversation, _) => conversation.messages).collect { case m: UserMessage =>
      m.content
    }
    val fenced = "(?s)<context>(.*?)</context>".r
    val seen   = prompts.flatMap(prompt => fenced.findAllMatchIn(prompt).map(_.group(1).trim))

    seen.distinct should contain theSameElementsAs OfflineRAGASExample.faithful.contexts
    // claim verification and context relevance see all three contexts of both samples
    seen should have size 12
  }
}
