import sbt._
import sbt.Keys._

/**
 * Running modules' tests concurrently (#3208).
 *
 * sbt's default `concurrentRestrictions` lets one forked test JVM run at a time, so `sbt "all a/test b/test"` still ran
 * one module's suites after another's. [[forks]] is how many test JVMs may run at once; [[split]] cuts one module's
 * suites into that many forked groups, for the modules whose tests are most of a coverage leg's time.
 */
object TestConcurrency {

  /** Test JVMs that may run at once: `-Dllm4s.testForks=N` or `LLM4S_TEST_FORKS`, else 1 (sbt's own default). */
  val forks: Int =
    sys.props
      .get("llm4s.testForks")
      .orElse(sys.env.get("LLM4S_TEST_FORKS"))
      .flatMap(s => scala.util.Try(s.trim.toInt).toOption)
      .filter(_ >= 1)
      .getOrElse(1)

  /** sbt's default restrictions (`Defaults.defaultRestrictions`), with [[forks]] forked test groups in place of one. */
  val restrictions: Seq[Tags.Rule] = Seq(
    Tags.limitAll(java.lang.Runtime.getRuntime.availableProcessors),
    Tags.limit(Tags.ForkedTestGroup, forks),
    Tags.exclusiveGroup(Tags.Clean)
  )

  /**
   * A module's suites in `n` forked groups (each its own JVM, with the module's fork options), dealt round-robin by
   * suite name so the split is the same on every run. With `n` = 1, or one suite, the default single group.
   */
  def split(n: Int): Def.Initialize[Task[Seq[Tests.Group]]] = Def.task {
    val groups = (Test / testGrouping).value
    if (n <= 1) groups
    else
      groups.flatMap { g =>
        val sorted = g.tests.sortBy(_.name)
        if (sorted.size <= 1) Seq(g)
        else
          sorted.zipWithIndex
            .groupBy(_._2 % n)
            .toSeq
            .sortBy(_._1)
            .map { case (i, ts) => g.withName(s"${g.name}-$i").withTests(ts.map(_._1)) }
      }
  }
}
