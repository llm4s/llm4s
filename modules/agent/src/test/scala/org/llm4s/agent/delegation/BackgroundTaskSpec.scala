package org.llm4s.agent.delegation

import org.llm4s.agent.graph.{ Checkpointer, InMemoryCheckpointer }
import org.scalatest.flatspec.AnyFlatSpec

class BackgroundTaskSpec extends AnyFlatSpec with BackgroundTaskBehaviours {
  protected def storage(): () => Checkpointer = {
    val store = new InMemoryCheckpointer()
    () => store
  }
}
