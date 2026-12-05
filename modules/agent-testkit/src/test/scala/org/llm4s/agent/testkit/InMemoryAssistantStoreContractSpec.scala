package org.llm4s.agent.testkit

import org.llm4s.agent.service.{ AssistantStore, InMemoryAssistantStore }
import org.scalatest.flatspec.AnyFlatSpec

import java.time.Clock

/** The reference store's assistants pass the contract every assistant store must pass; it is the first to (#2448). */
class InMemoryAssistantStoreContractSpec extends AnyFlatSpec with AssistantStoreContract {
  protected def newStore(clock: Clock): AssistantStore = new InMemoryAssistantStore(clock)
}
