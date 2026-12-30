package org.llm4s.samples.tapir

import org.llm4s.agent.AgentStatus
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class TapirEndpointToolsExampleSpec extends AnyFlatSpec with Matchers {
  private val run = TapirEndpointToolsExample.run().fold(error => fail(error.formatted), identity)

  "TapirEndpointToolsExample" should "complete the order lookup and cancellation" in {
    run.result.status shouldBe AgentStatus.Completed("Order 42 (9.50) is cancelled.")
  }

  it should "suspend once for cancel_order and call the model three times" in {
    run.approvalRequests should have size 1
    run.approvalRequests.map(_.call.name) shouldBe Vector("cancel_order")
    run.modelCalls shouldBe 3
  }

  it should "show the model the order returned by the stub endpoint" in {
    val order = run.getOrderResult.getOrElse(fail("the get_order tool result was not recorded"))
    ujson.read(order) shouldBe ujson.Obj("id" -> "42", "status" -> "open", "total" -> 9.5)
  }
}
