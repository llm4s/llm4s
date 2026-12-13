package org.llm4s.samples.zio

import org.llm4s.agent.graph.{ CheckpointStatus, InMemoryCheckpointer }
import org.llm4s.samples.zio.AgentStreamZIOOfflineExample.*
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }
import org.llm4s.zio.{ AgentStreamItem, LLMClientZ }
import zio.ZIO
import zio.test.*

/**
 * [[AgentStreamZIOOfflineExample]]: a streamed turn over the scripted client delivers the answer as several deltas and
 * one `Done`, last; a turn whose stream stops after its first delta is cancelled, and `recover` completes it.
 */
object AgentStreamZIOOfflineExampleSpec extends ZIOSpecDefault {

  def spec = suite("AgentStreamZIOOfflineExample")(
    test("streams the scripted answer as deltas, then one Done with that answer") {
      val client = ScriptedLLMClient.sequence(Reply.text(Answer)).withChunkSize(8)
      for {
        agent <- agentOf(LLMClientZ(client), InMemoryCheckpointer())
        items <- streamTurn(agent, Question)(_ => ZIO.unit)
        dones = items.collect { case AgentStreamItem.Done(result) => result }
      } yield assertTrue(
        deltas(items).size > 1,
        deltas(items).mkString == Answer,
        dones.size == 1,
        items.lastOption.exists(_.isInstanceOf[AgentStreamItem.Done]),
        dones.head.answer.contains(Answer),
        client.calls.size == 1,
        client.calls.head.streamed
      )
    },
    test("stopping the stream after the first delta cancels the run, and recover completes the thread") {
      val store  = InMemoryCheckpointer()
      val client = scripted
      val model  = SlowOnceModel(client)
      for {
        agent <- agentOf(LLMClientZ(model), store)
        first <- streamTurn(agent, Question)(_ => ZIO.unit)
        after <- interruptThenRecover(agent, model, store)(_ => ZIO.unit)
      } yield assertTrue(
        deltas(first).mkString == Answer,
        after.deltas.size == 1,
        ShortAnswer.startsWith(after.deltas.head),
        after.deltas.head != ShortAnswer,
        after.status.contains(CheckpointStatus.Running),
        after.recovered.answer.contains(ShortAnswer),
        client.calls.size == 3
      )
    }
  )
}
