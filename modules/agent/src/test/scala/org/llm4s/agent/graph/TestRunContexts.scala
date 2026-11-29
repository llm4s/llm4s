package org.llm4s.agent.graph

/** A plain [[RunContext]] for specs outside this package, which cannot call its constructor. */
private[agent] object TestRunContexts:
  def plain(thread: String = "t"): RunContext =
    new RunContext(
      RunConfig(),
      RunPosition(ThreadId(thread), RunId("r"), "r/0", TaskId("0.0"), NodeId("n"), 0, Some(FencingToken(1L))),
      NodeEventSink.none
    )
