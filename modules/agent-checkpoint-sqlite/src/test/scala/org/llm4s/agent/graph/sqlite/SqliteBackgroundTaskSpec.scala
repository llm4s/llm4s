package org.llm4s.agent.graph.sqlite

import org.llm4s.agent.delegation.BackgroundTaskBehaviours
import org.llm4s.agent.graph.Checkpointer
import org.scalatest.flatspec.AnyFlatSpec

import java.time.Clock

class SqliteBackgroundTaskSpec extends AnyFlatSpec with BackgroundTaskBehaviours {
  protected def storage(): () => Checkpointer = {
    val db = SqliteFiles.fresh()
    () => SqliteFiles.opened(db, Clock.systemUTC())
  }
}
