package org.llm4s.samples.graph

import org.llm4s.agent.graph.*
import org.llm4s.error.{ ExecutionError, ServiceError }
import org.llm4s.types.ProviderModelTypes.ProviderId
import org.llm4s.types.Result

import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.*

/**
 * The graph runtime with no model: a fan-out and a join, a retried node, a node cache and the Mermaid diagram.
 *
 * The first graph is the word count of the graphs guide ("A complete example"): `split` fans one `measure` task out
 * per paragraph, a dynamic join waits for all of them, and `sum` routes to `long` or `short`. The second graph has a
 * node `lookup` that fails twice with a retryable 503 before it answers; its `RetryPolicy` runs it again inside the
 * run, and its `CachePolicy` answers the same input on the next run without running it at all. Last, the word-count
 * graph is printed as a Mermaid flowchart: it draws the declared structure, so the fan-out and the route `sum` picks
 * at run time are not in it, but the join is.
 *
 * Run with no API key or network access:
 * `sbt "samples/runMain org.llm4s.samples.graph.OfflineGraphRuntimeExample"`
 */
object OfflineGraphRuntimeExample {

  /** The text the word count runs on: two paragraphs, seven words. */
  val Text: String = "One two three.\n\nFour five six seven."

  /** How many times `lookup` fails before it answers. */
  val Failures: Int = 2

  /**
   * What the sample did, for `main` to print and for the spec to check.
   *
   * @param wordCount  the word count's output: the total and the verdict
   * @param firstRuns  how many times `lookup` ran during the first run: its failures and the attempt that answered
   * @param secondRuns how many more times it ran during the second run, with the same input
   * @param definition what `lookup` answered, on both runs
   * @param mermaid    the word-count graph as a Mermaid flowchart
   */
  final case class Outcome(
    wordCount: (Int, String),
    firstRuns: Int,
    secondRuns: Int,
    definition: (String, String),
    mermaid: String
  )

  /** The word-count graph of the guide, its output the total and the verdict. */
  def wordCountGraph(): Result[CompiledGraph[String, (Int, String)]] = {
    val words   = StateKey.appending[Int]("words")
    val total   = StateKey.replace[Int]("total", 0)
    val verdict = StateKey.replace[String]("verdict", "")

    val b = GraphBuilder("word-count", "v1")

    // one task per paragraph: all of them run in the same superstep
    val measure = b.node[String]("measure", writes = Set(words)) { (paragraph, _, _) =>
      NodeResult.Continue(Command.empty.update(words, paragraph.split("\\s+").count(_.nonEmpty)))
    }
    val longDoc = b.node[Unit]("long", writes = Set(verdict)) { (_, _, _) =>
      NodeResult.Continue(Command.empty.update(verdict, "long"))
    }
    val shortDoc = b.node[Unit]("short", writes = Set(verdict)) { (_, _, _) =>
      NodeResult.Continue(Command.empty.update(verdict, "short"))
    }
    // runs once every measure task has committed, then picks a branch
    val sum = b.node[Unit]("sum", writes = Set(total)) { (_, state, _) =>
      NodeResult.fromResult(state.get(words).map { counts =>
        val n = counts.sum
        Command.empty.update(total, n).goto(if (n > 10) longDoc else shortDoc)
      })
    }
    val measured = b.dynamicJoin("measured", sum)
    // the entry node: clear the previous run's counts, then fan out
    val split = b.node[String]("split", writes = Set(words)) { (text, _, _) =>
      NodeResult.Continue(Command.empty.remove(words).fanOut(measured, measure, text.split("\n\n").toVector))
    }

    b.compile(split)(state => state.get(total).flatMap(n => state.get(verdict).map(n -> _)))
  }

  /**
   * A graph whose node `lookup` fails `Failures` times with a 503, then answers; `runs` counts every time its body
   * ran.
   */
  def lookupGraph(runs: AtomicInteger): Result[CompiledGraph[String, String]] = {
    val definition = StateKey.replace[String]("definition", "")
    val b          = GraphBuilder("glossary", "v1")

    val lookup = b.node[String](
      "lookup",
      writes = Set(definition),
      retry = RetryPolicy(maxAttempts = 3, initialBackoff = 10.millis),
      cache = Some(CachePolicy(ttl = Some(10.minutes), maxEntries = 16))
    ) { (term, _, _) =>
      if (runs.incrementAndGet() <= Failures)
        NodeResult.Fail(ServiceError(503, ProviderId("demo"), "temporarily unavailable"))
      else NodeResult.Continue(Command.empty.update(definition, s"$term: a value that never changes"))
    }
    val ask = b.node[String]("ask")((term, _, _) => NodeResult.Continue(Command.empty.send(lookup, term)))

    b.compile(ask)(_.get(definition))
  }

  /** Starts `graph` on a new in-memory thread and waits for its output. */
  private def complete[I, O](runtime: GraphRuntime, thread: String, graph: CompiledGraph[I, O], input: I): Result[O] =
    for {
      handle <- runtime.start(ThreadId(thread), graph, input)
      done   <- handle.await()
      output <- done match {
        case RunResult.Completed(_, output, _) => Right(output)
        case other                             => Left(ExecutionError(s"$thread did not complete: $other", "graph"))
      }
    } yield output

  def run(): Result[Outcome] = {
    val runtime = GraphRuntime.inMemory()
    val runs    = new AtomicInteger()
    for {
      wordCount <- wordCountGraph()
      counted   <- complete(runtime, "doc-1", wordCount, Text)
      glossary  <- lookupGraph(runs)
      first     <- complete(runtime, "glossary-1", glossary, "immutable")
      firstRuns = runs.get
      second <- complete(runtime, "glossary-2", glossary, "immutable")
    } yield Outcome(counted, firstRuns, runs.get - firstRuns, (first, second), wordCount.toMermaid)
  }

  def main(args: Array[String]): Unit =
    run() match {
      case Right(outcome) =>
        val (n, verdict) = outcome.wordCount
        println(s"Word count: $n words, $verdict")
        println()
        println(s"lookup, first run:  ran ${outcome.firstRuns} times (${Failures} failures, then an answer)")
        println(s"  ${outcome.definition._1}")
        println(s"lookup, second run: ran ${outcome.secondRuns} times (the cache answered)")
        println(s"  ${outcome.definition._2}")
        println()
        println("The word-count graph as Mermaid:")
        println(outcome.mermaid)
      case Left(error) =>
        println(s"Offline graph runtime example failed: ${error.formatted}")
        sys.exit(1)
    }
}
