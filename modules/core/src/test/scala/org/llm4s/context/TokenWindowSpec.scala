package org.llm4s.context

import org.llm4s.error.ValidationError
import org.llm4s.llmconnect.model.{ AssistantMessage, Conversation, UserMessage }
import org.llm4s.types.HeadroomPercent
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class TokenWindowSpec extends AnyFlatSpec with Matchers {

  private def headroomOf(ratio: Double): HeadroomPercent =
    HeadroomPercent.create(ratio).getOrElse(fail(s"invalid headroom $ratio"))

  val counter: ConversationTokenCounter = ContextTestFixtures.createSimpleCounter()

  // ============ trimToBudget - Basic Functionality ============

  "TokenWindow.trimToBudget" should "return original conversation when within budget" in {
    val conversation = ContextTestFixtures.smallConversation
    val budget       = 1000 // Large budget

    val result = TokenWindow.trimToBudget(conversation, counter, budget)

    result.isRight shouldBe true
    val window = result.toOption.get
    window.wasTrimmed shouldBe false
    window.removedMessageCount shouldBe 0
    window.conversation.messages.length shouldBe conversation.messages.length
  }

  it should "trim oldest messages when over budget" in {
    val conversation = ContextTestFixtures.largeConversation // 20 Q&A pairs = 40 messages
    val budget       = 100                                   // Small budget to force trimming

    val result = TokenWindow.trimToBudget(conversation, counter, budget)

    result.isRight shouldBe true
    val window = result.toOption.get
    window.wasTrimmed shouldBe true
    window.removedMessageCount should be > 0
    window.conversation.messages.length should be < conversation.messages.length
  }

  it should "preserve pinned HISTORY_SUMMARY messages" in {
    val conversation = ContextTestFixtures.conversationWithDigest
    val budget       = 50 // Small budget to force trimming

    val result = TokenWindow.trimToBudget(conversation, counter, budget)

    result.isRight shouldBe true
    val window = result.toOption.get
    // First message should be the HISTORY_SUMMARY
    window.conversation.messages.headOption.exists(_.content.contains("[HISTORY_SUMMARY]")) shouldBe true
  }

  it should "not pin a non-system message that only quotes the HISTORY_SUMMARY marker" in {
    val quoting = UserMessage("[HISTORY_SUMMARY]\nThis user pasted a digest into their question.")
    val conversation = Conversation(
      quoting +: ContextTestFixtures.conversationWithDigest.messages.drop(1)
    )
    val budget = 50 // Small budget to force trimming

    val window = TokenWindow.trimToBudget(conversation, counter, budget).fold(e => fail(e.formatted), identity)

    window.wasTrimmed shouldBe true
    window.conversation.messages should not contain quoting
  }

  it should "apply headroom percentage correctly" in {
    val conversation = ContextTestFixtures.mediumConversation
    val budget       = 100
    val headroom     = headroomOf(0.20) // 20% headroom = effective budget of 80

    val result = TokenWindow.trimToBudget(conversation, counter, budget, headroom)

    result.isRight shouldBe true
    val window = result.toOption.get
    // Trimming attempts to fit within effective budget, but may be slightly over
    // due to message granularity. Verify we're at least trimming.
    window.usage.currentTokens should be < budget
  }

  // ============ trimToBudget - Validation ============

  it should "reject negative budget" in {
    val conversation = ContextTestFixtures.smallConversation

    val result = TokenWindow.trimToBudget(conversation, counter, -100)

    result.isLeft shouldBe true
    result.swap.toOption.get shouldBe a[ValidationError]
  }

  it should "reject zero budget" in {
    val conversation = ContextTestFixtures.smallConversation

    val result = TokenWindow.trimToBudget(conversation, counter, 0)

    result.isLeft shouldBe true
    result.swap.toOption.get shouldBe a[ValidationError]
  }

  it should "reject empty conversation" in {
    val result = TokenWindow.trimToBudget(ContextTestFixtures.emptyConversation, counter, 100)

    result.isLeft shouldBe true
    result.swap.toOption.get shouldBe a[ValidationError]
  }

  // ============ fitsInBudget ============

  "TokenWindow.fitsInBudget" should "return true when conversation fits" in {
    val conversation = ContextTestFixtures.smallConversation
    val budget       = 1000

    TokenWindow.fitsInBudget(conversation, counter, budget) shouldBe true
  }

  it should "return false when conversation exceeds budget" in {
    val conversation = ContextTestFixtures.largeConversation
    val budget       = 50 // Very small budget

    TokenWindow.fitsInBudget(conversation, counter, budget) shouldBe false
  }

  it should "account for headroom in budget check" in {
    val conversation = ContextTestFixtures.mediumConversation
    val tokens       = counter.countConversation(conversation)

    // With 0% headroom, exact budget should fit
    TokenWindow.fitsInBudget(conversation, counter, tokens, HeadroomPercent.Zero) shouldBe true

    // With 50% headroom, same budget should not fit
    TokenWindow.fitsInBudget(conversation, counter, tokens, headroomOf(0.50)) shouldBe false
  }

  // ============ getUsageInfo ============

  "TokenWindow.getUsageInfo" should "calculate correct utilization percentage" in {
    val conversation = ContextTestFixtures.smallConversation
    val tokens       = counter.countConversation(conversation)
    val budget       = tokens * 2 // 50% utilization

    val info = TokenWindow.getUsageInfo(conversation, counter, budget)

    info.currentTokens shouldBe tokens
    info.budgetLimit shouldBe budget
    info.withinBudget shouldBe true
    info.utilizationPercentage shouldBe 50
  }

  it should "report correct withinBudget status" in {
    val conversation = ContextTestFixtures.smallConversation
    val tokens       = counter.countConversation(conversation)

    // Under budget
    val infoUnder = TokenWindow.getUsageInfo(conversation, counter, tokens + 100)
    infoUnder.withinBudget shouldBe true

    // Over budget
    val infoOver = TokenWindow.getUsageInfo(conversation, counter, tokens - 10)
    infoOver.withinBudget shouldBe false
  }

  it should "return zero utilization when budget is zero" in {
    val conversation = ContextTestFixtures.smallConversation
    val info         = TokenWindow.getUsageInfo(conversation, counter, 0)

    info.utilizationPercentage shouldBe 0
    info.withinBudget shouldBe false
    info.budgetLimit shouldBe 0
  }

  // ============ Edge Cases ============

  "TokenWindow" should "handle single message conversation" in {
    val conversation = ContextTestFixtures.singleMessageConversation
    val budget       = 1000

    val result = TokenWindow.trimToBudget(conversation, counter, budget)

    result.isRight shouldBe true
    result.toOption.get.conversation.messages.length shouldBe 1
  }

  it should "trim to single message if budget is very tight" in {
    val conversation = ContextTestFixtures.mediumConversation
    val budget       = 35 // Very small: only the newest message and the conversation overhead fit

    val result = TokenWindow.trimToBudget(conversation, counter, budget)

    result.isRight shouldBe true
    val window = result.toOption.get
    window.wasTrimmed shouldBe true
    window.conversation.messages.length should be >= 1
  }

  it should "count the conversation overhead when deciding which turns fit" in {
    val newest       = UserMessage("second question")
    val lastTwo      = Seq(AssistantMessage("first answer"), newest)
    val conversation = Conversation(UserMessage("first question") +: lastTwo)
    // Room for the last two messages, but not for them and the overhead every conversation also costs.
    val budget = counter.countConversation(Conversation(lastTwo)) - 1
    lastTwo.map(counter.countMessage).sum should be <= budget

    val window = TokenWindow.trimToBudget(conversation, counter, budget, HeadroomPercent.Zero).toOption.get

    TokenWindow.fitsInBudget(window.conversation, counter, budget, HeadroomPercent.Zero) shouldBe true
    window.usage.withinBudget shouldBe true
    window.conversation.messages shouldBe Seq(newest)
  }

  it should "never return a conversation larger than the effective budget" in {
    val conversation = ContextTestFixtures.mediumConversation
    for {
      budget   <- 20 to 200
      headroom <- Seq(HeadroomPercent.Zero, HeadroomPercent.Standard)
      window   <- TokenWindow.trimToBudget(conversation, counter, budget, headroom).toOption
    } withClue(s"budget $budget, headroom $headroom: ") {
      counter.countConversation(window.conversation) should be <= (budget * (1.0 - headroom.asRatio)).toInt
    }
  }
}
