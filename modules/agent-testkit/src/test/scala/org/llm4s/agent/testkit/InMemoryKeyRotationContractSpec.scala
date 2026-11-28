package org.llm4s.agent.testkit

import org.llm4s.agent.graph.{ Checkpointer, InMemoryCheckpointer }
import org.scalatest.flatspec.AnyFlatSpec

/** Key rotation over the reference store (#3242): a rewrap makes a retired key droppable. */
class InMemoryKeyRotationContractSpec extends AnyFlatSpec with KeyRotationContract:
  protected def newStore(): Checkpointer = new InMemoryCheckpointer()
